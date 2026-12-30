package com.codepulse.service.eval.retrieval;

import com.codepulse.config.AiProperties;
import com.codepulse.entity.CodeSymbol;
import com.codepulse.mapper.CodeSymbolMapper;
import com.codepulse.service.parser.GenericCodeSplitter;
import com.codepulse.service.parser.JavaAstCodeParser;
import com.codepulse.service.retrieval.SiliconFlowRerankService;
import com.codepulse.service.security.AiConcurrencyGuard;
import com.codepulse.service.vector.EmbeddingService;
import com.codepulse.service.vector.QdrantVectorService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 1C 真实评测代码离线全路径自测（零外网、零 Docker、零 {@code .env}，仅用本机回环 HTTP 桩与假凭据）。
 * <p>
 * 覆盖：
 * <ul>
 *     <li>配置 Fail-Closed、固定网关与免费模型白名单（禁 Chat/Pro）、异常与日志全量脱敏；</li>
 *     <li>向量批次二进制指纹缓存（命中/错配/损坏兜底）与单题检查点续跑（复用成功/重跑失败）；</li>
 *     <li>端到端验证生产 {@link EmbeddingService}、{@link QdrantVectorService}、{@link SiliconFlowRerankService}、
 *         同集合独立 {@code repoId} 隔离（1001 vs 101001）、429 限速退避恢复、断点续跑 0 重复建索引、
 *         不跨组缓存查询向量（A/B/D/E 独立调用 embedQuery）、RRF 同 {@code pointId} 合并及真实报告输出。</li>
 * </ul>
 */
class RetrievalLiveEvalOfflineTest {

    private static final String FAKE_API_KEY = "sk-fake-live-eval-secret-key-999999";
    private static final String FAKE_DB_PASS = "fake-eval-db-pass-888888";
    private static final String COMMIT_SHA = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    private final ObjectMapper objectMapper = new ObjectMapper();

    private HttpServer stubServer;
    private final AtomicInteger embedApiCalls = new AtomicInteger(0);
    private final AtomicInteger embed429Remaining = new AtomicInteger(0);
    private final AtomicInteger rerankApiCalls = new AtomicInteger(0);
    private final AtomicInteger rerankFailRemaining = new AtomicInteger(0);
    private final Map<String, StoredQdrantPoint> qdrantPoints = new ConcurrentHashMap<>();
    private final List<Long> queriedQdrantRepoIds = java.util.Collections.synchronizedList(new ArrayList<>());
    private volatile boolean collectionExists = false;

    @BeforeEach
    void setUp() throws IOException {
        embedApiCalls.set(0);
        embed429Remaining.set(0);
        rerankApiCalls.set(0);
        rerankFailRemaining.set(0);
        qdrantPoints.clear();
        queriedQdrantRepoIds.clear();
        collectionExists = false;

        stubServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubServer.createContext("/v1/embeddings", this::handleEmbeddings);
        stubServer.createContext("/v1/rerank", this::handleRerank);
        stubServer.createContext("/collections/", this::handleQdrant);
        stubServer.start();
    }

    @AfterEach
    void tearDown() {
        if (stubServer != null) {
            stubServer.stop(0);
        }
    }

    @Test
    void shouldEnforceFailClosedSecretsFixedGatewayFreeModelAllowlistAndRedaction() {
        Map<String, String> validEnv = Map.of(
                RetrievalLiveEvalConfig.ENV_SILICONFLOW_API_KEY, FAKE_API_KEY,
                RetrievalLiveEvalConfig.ENV_DB_PASSWORD, FAKE_DB_PASS
        );

        // 1. 缺 SILICONFLOW_API_KEY -> Fail-Closed
        assertThatThrownBy(() -> RetrievalLiveEvalConfig.fromProviders(
                k -> null, Map.of(RetrievalLiveEvalConfig.ENV_DB_PASSWORD, FAKE_DB_PASS)::get, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(RetrievalLiveEvalConfig.ENV_SILICONFLOW_API_KEY);

        // 2. 缺 CODEPULSE_EVAL_DB_PASSWORD -> Fail-Closed
        assertThatThrownBy(() -> RetrievalLiveEvalConfig.fromProviders(
                k -> null, Map.of(RetrievalLiveEvalConfig.ENV_SILICONFLOW_API_KEY, FAKE_API_KEY)::get, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(RetrievalLiveEvalConfig.ENV_DB_PASSWORD);

        // 3. 拒绝非固定硅基流动网关
        assertThatThrownBy(() -> RetrievalLiveEvalConfig.fromProviders(
                Map.of(RetrievalLiveEvalConfig.PROP_SILICONFLOW_BASE_URL, "https://evil.example.com/v1")::get,
                validEnv::get, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("固定网关");

        // 4. 拒绝 Pro 付费模型或 Chat 模型
        assertThatThrownBy(() -> RetrievalLiveEvalConfig.fromProviders(
                Map.of(RetrievalLiveEvalConfig.PROP_EMBEDDING_MODEL, "Pro/BAAI/bge-m3")::get,
                validEnv::get, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Pro");
        assertThatThrownBy(() -> RetrievalLiveEvalConfig.fromProviders(
                Map.of(RetrievalLiveEvalConfig.PROP_RERANK_MODEL, "deepseek-ai/DeepSeek-V4.1-Flash")::get,
                validEnv::get, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("BAAI/bge-reranker-v2-m3");

        // 5. 合法默认配置：固定免费模型、清空 Chat 配置、toString 与脱敏绝不泄漏密钥/认证头
        RetrievalLiveEvalConfig cfg = RetrievalLiveEvalConfig.fromProviders(k -> null, validEnv::get, false);
        AiProperties ai = cfg.toAiProperties();
        assertThat(ai.getSiliconflow().getBaseUrl()).isEqualTo(RetrievalLiveEvalConfig.FIXED_SILICONFLOW_BASE_URL);
        assertThat(ai.getSiliconflow().getEmbeddingModel()).isEqualTo("BAAI/bge-m3");
        assertThat(ai.getSiliconflow().getRerankModel()).isEqualTo("BAAI/bge-reranker-v2-m3");
        assertThat(ai.getSiliconflow().getChatModel()).isEmpty();
        assertThat(ai.getLlm().getBaseUrl()).isEmpty();
        assertThat(ai.getLlm().getApiKey()).isEmpty();
        assertThat(cfg.toString()).doesNotContain(FAKE_API_KEY).doesNotContain(FAKE_DB_PASS);

        String dirtyLog = "HTTP 401 Authorization: Bearer " + FAKE_API_KEY + " password=" + FAKE_DB_PASS;
        String cleanLog = cfg.sanitizeMessage(dirtyLog);
        assertThat(cleanLog).doesNotContain(FAKE_API_KEY).doesNotContain(FAKE_DB_PASS).contains("[REDACTED]");

        // 6. 同集合策略隔离 repoId 映射
        assertThat(RetrievalLiveEvalConfig.storageRepoIdFor(1001L, RetrievalAblationGroup.ChunkingStrategy.JAVA_AST))
                .isEqualTo(1001L);
        assertThat(RetrievalLiveEvalConfig.storageRepoIdFor(1001L, RetrievalAblationGroup.ChunkingStrategy.GENERIC_LINE_80_15))
                .isEqualTo(101001L);
    }

    @Test
    void shouldPersistAndValidateVectorBatchCacheAndQueryCheckpoints(@TempDir Path tempDir) throws Exception {
        LiveEvalVectorCache cache = new LiveEvalVectorCache(tempDir.resolve("vector-cache"));
        List<String> texts = List.of("chunk-1", "chunk-2");
        String fp = LiveEvalVectorCache.computeBatchFingerprint("BAAI/bge-m3", texts);
        String scope = LiveEvalVectorCache.scopeKey(1001L, RetrievalAblationGroup.ChunkingStrategy.JAVA_AST, COMMIT_SHA);

        assertThat(cache.loadBatch(scope, 0, "BAAI/bge-m3", fp, 2)).isEmpty();
        cache.saveBatch(scope, 0, "BAAI/bge-m3", fp, List.of(new float[]{0.1f, 0.2f}, new float[]{0.3f, 0.4f}));

        // 命中缓存
        Optional<List<float[]>> loaded = cache.loadBatch(scope, 0, "BAAI/bge-m3", fp, 2);
        assertThat(loaded).isPresent();
        assertThat(loaded.get()).hasSize(2);
        assertThat(loaded.get().get(0)).containsExactly(0.1f, 0.2f);

        // 切换模型名或文本指纹 -> 不命中
        assertThat(cache.loadBatch(scope, 0, "other-model", fp, 2)).isEmpty();
        String otherFp = LiveEvalVectorCache.computeBatchFingerprint("BAAI/bge-m3", List.of("chunk-1", "changed"));
        assertThat(cache.loadBatch(scope, 0, "BAAI/bge-m3", otherFp, 2)).isEmpty();

        // 损坏缓存文件 -> 安全返回 empty 以便回退重算
        Path batchFile = cache.resolveBatchFile(scope, 0, fp);
        Files.write(batchFile, new byte[]{1, 2, 3, 4});
        assertThat(cache.loadBatch(scope, 0, "BAAI/bge-m3", fp, 2)).isEmpty();

        // 检查点：成功样本可续跑复用，失败样本自动重跑
        LiveEvalQueryCheckpointStore cpStore = new LiveEvalQueryCheckpointStore(tempDir.resolve("checkpoints"), objectMapper);
        RetrievalAblationRunner.AblationHyperParams hp = RetrievalAblationRunner.AblationHyperParams.standard();
        RetrievalEvalDataset.EvalQuestion q = new RetrievalEvalDataset.EvalQuestion(
                "HIKARI-01", "brettwooldridge/HikariCP", COMMIT_SHA,
                RetrievalEvalDataset.QuestionCategory.EXACT_SYMBOL, "q",
                List.of(new RetrievalEvalDataset.EvidenceSpec("E1", "src/main/java/demo/A.java", 1, 5, "a", true, "a"))
        );

        var okRun = new RetrievalAblationRunner.QueryGroupRun(
                RetrievalAblationGroup.B_AST_VECTOR, q.id(), q.repoKey(), 1001L, COMMIT_SHA,
                q.category(), q.question(), List.of(), List.of(), List.of(), List.of(), List.of(),
                new RetrievalAblationRunner.StageTimingsMs(5, 0, 0, 0, 5), false, false, false, false, false, "", 0
        );
        cpStore.save(okRun, "BAAI/bge-m3", "BAAI/bge-reranker-v2-m3", hp, "");
        assertThat(cpStore.loadResumable(RetrievalAblationGroup.B_AST_VECTOR, q, 1001L, "BAAI/bge-m3", "BAAI/bge-reranker-v2-m3", hp))
                .isPresent();

        var failedRun = new RetrievalAblationRunner.QueryGroupRun(
                RetrievalAblationGroup.E_AST_RRF_RERANK, q.id(), q.repoKey(), 1001L, COMMIT_SHA,
                q.category(), q.question(), List.of(), List.of(), List.of(), List.of(), List.of(),
                new RetrievalAblationRunner.StageTimingsMs(5, 2, 1, 3, 11), true, false, true, true, false, "transient", 0
        );
        cpStore.save(failedRun, "BAAI/bge-m3", "BAAI/bge-reranker-v2-m3", hp, "transient");
        assertThat(cpStore.loadResumable(RetrievalAblationGroup.E_AST_RRF_RERANK, q, 1001L, "BAAI/bge-m3", "BAAI/bge-reranker-v2-m3", hp))
                .isEmpty();
    }

    @Test
    void shouldRunEndToEndLoopbackLiveOrchestrationWith429RetryCacheResumeAndIsolation(@TempDir Path tempDir) throws Exception {
        String loopbackBase = "http://127.0.0.1:" + stubServer.getAddress().getPort();
        Map<String, String> props = Map.of(
                RetrievalLiveEvalConfig.PROP_SILICONFLOW_BASE_URL, loopbackBase + "/v1",
                RetrievalLiveEvalConfig.PROP_QDRANT_URL, loopbackBase,
                RetrievalLiveEvalConfig.PROP_QDRANT_COLLECTION, "cp_eval_1c",
                RetrievalLiveEvalConfig.PROP_OUTPUT_DIR, tempDir.toString(),
                RetrievalLiveEvalConfig.PROP_EMBED_CONCURRENCY, "2",
                RetrievalLiveEvalConfig.PROP_EMBED_BASE_BACKOFF_MS, "50",
                RetrievalLiveEvalConfig.PROP_EMBED_MAX_RETRIES, "4",
                RetrievalLiveEvalConfig.PROP_RESUME, "true"
        );
        Map<String, String> env = Map.of(
                RetrievalLiveEvalConfig.ENV_SILICONFLOW_API_KEY, FAKE_API_KEY,
                RetrievalLiveEvalConfig.ENV_DB_PASSWORD, FAKE_DB_PASS
        );

        RetrievalLiveEvalConfig config = RetrievalLiveEvalConfig.fromProviders(props::get, env::get, true);
        AiProperties aiProps = config.toAiProperties();
        OkHttpClient http = new OkHttpClient.Builder()
                .connectTimeout(Duration.ofSeconds(5))
                .readTimeout(Duration.ofSeconds(10))
                .build();

        EmbeddingService embeddingService = new EmbeddingService(aiProps, new AiConcurrencyGuard(config.toCodePulseProperties()));
        QdrantVectorService qdrantVectorService = new QdrantVectorService(aiProps, http, objectMapper);
        SiliconFlowRerankService rerankService = new SiliconFlowRerankService(aiProps, http, objectMapper);

        InMemoryBackedSymbolRepo stubSymbolRepo = new InMemoryBackedSymbolRepo(objectMapper);
        RetrievalAblationPorts.VectorSearchPort vectorPort =
                new LiveEvalStorageAdapter.ScopedLiveVectorAdapter(embeddingService, qdrantVectorService, config);
        RetrievalAblationPorts.KeywordSearchPort keywordPort =
                LiveEvalStorageAdapter.createLiveKeywordPort(stubSymbolRepo, objectMapper);
        RetrievalAblationPorts.RerankPort rerankPort =
                new LiveEvalStorageAdapter.ResilientLiveRerankAdapter(rerankService, config);

        String sampleJava = """
                package demo;

                public class ConnectionPool {
                    public String borrowConnection(long timeoutMs) {
                        if (timeoutMs <= 0) {
                            throw new IllegalArgumentException("invalid timeout");
                        }
                        return acquireSlot();
                    }

                    private String acquireSlot() {
                        return "conn-ok";
                    }
                }
                """;

        RetrievalEvalDataset.DatasetDocument miniDataset = new RetrievalEvalDataset.DatasetDocument(
                "1.1", "1C 回环桩测试集",
                List.of(new RetrievalEvalDataset.RepoTarget("demo/pool", "work/eval/unused", 1001L, COMMIT_SHA)),
                List.of(new RetrievalEvalDataset.EvalQuestion(
                        "DEMO-01", "demo/pool", COMMIT_SHA,
                        RetrievalEvalDataset.QuestionCategory.EXACT_SYMBOL,
                        "ConnectionPool.borrowConnection 如何校验 timeoutMs 并调用 acquireSlot？",
                        List.of(new RetrievalEvalDataset.EvidenceSpec(
                                "E1", "src/main/java/demo/ConnectionPool.java", 4, 9, "borrowConnection", true, "acquireSlot"))
                ))
        );

        LiveEvalOrchestrator orchestrator = new LiveEvalOrchestrator(
                config,
                new JavaAstCodeParser(),
                new GenericCodeSplitter(),
                embeddingService,
                qdrantVectorService,
                stubSymbolRepo,
                vectorPort,
                keywordPort,
                rerankPort,
                new LiveEvalVectorCache(config.vectorCacheDir()),
                new LiveEvalQueryCheckpointStore(config.checkpointDir(), objectMapper),
                objectMapper,
                repo -> List.of(new GitTreeSourceLoader.LoadedSourceFile(
                        "src/main/java/demo/ConnectionPool.java", sampleJava, 14, sampleJava.length()))
        );

        // 注入 1 次 HTTP 429 验证限速退避自动恢复
        embed429Remaining.set(1);

        // 第 1 次运行：完整建 2 套索引（Generic=101001 + AST=1001）+ 五组独立计时查询
        LiveEvalOrchestrator.LiveEvalOutcome first = orchestrator.execute(
                miniDataset, RetrievalAblationRunner.RunSelection.all());

        assertThat(first.executionMode()).isEqualTo(LiveEvalOrchestrator.EXECUTION_MODE_REAL_LIVE_1C);
        assertThat(first.totalRunCount()).isEqualTo(5);
        assertThat(first.liveExecutedCount()).isEqualTo(5);
        assertThat(first.checkpointResumedCount()).isEqualTo(0);
        assertThat(first.totalFailedCount()).isEqualTo(0);
        assertThat(first.totalDegradedCount()).isEqualTo(0);
        assertThat(first.indexSummaries()).hasSize(2);
        assertThat(first.indexSummaries()).extracting(LiveEvalOrchestrator.IndexBuildSummary::storageRepoId)
                .containsExactlyInAnyOrder(101001L, 1001L);

        // 验证同集合内 A 组查 101001、B/D/E 查 1001，且 A/B/D/E 各自独立 embedQuery（共 2 索引批 + 4 查询 + 1 次 429 重试 = 7 次嵌入调用）
        assertThat(queriedQdrantRepoIds).containsExactly(101001L, 1001L, 1001L, 1001L);
        assertThat(embedApiCalls.get()).isGreaterThanOrEqualTo(6);
        assertThat(rerankApiCalls.get()).isEqualTo(1);

        // 验证 D 组 RRF 融合准确合并了向量路（Qdrant AST）与关键词路（MySQL AST）同 pointId 候选
        var runD = first.execution().runsByGroup().get(RetrievalAblationGroup.D_AST_RRF).get(0);
        assertThat(runD.rrfCandidates()).anySatisfy(c ->
                assertThat(c.getRecallSources()).contains("VECTOR", "KEYWORD"));

        // 验证报告明确标识 REAL_LIVE_EVAL_1C 且不含任何密钥
        String md = Files.readString(first.reportPaths().latestMarkdown(), StandardCharsets.UTF_8);
        assertThat(md).contains("REAL_LIVE_EVAL_1C").contains("1C 真实评测报告")
                .doesNotContain(FAKE_API_KEY).doesNotContain(FAKE_DB_PASS);

        // 第 2 次运行（断点续跑）：索引全部命中本地向量缓存，查询全部命中检查点 -> 0 次新 Embedding / Rerank 调用！
        int embedCallsAfterFirst = embedApiCalls.get();
        int rerankCallsAfterFirst = rerankApiCalls.get();
        LiveEvalOrchestrator.LiveEvalOutcome resumed = orchestrator.execute(
                miniDataset, RetrievalAblationRunner.RunSelection.all());

        assertThat(resumed.totalRunCount()).isEqualTo(5);
        assertThat(resumed.liveExecutedCount()).isEqualTo(0);
        assertThat(resumed.checkpointResumedCount()).isEqualTo(5);
        assertThat(embedApiCalls.get()).isEqualTo(embedCallsAfterFirst);
        assertThat(rerankApiCalls.get()).isEqualTo(rerankCallsAfterFirst);

        http.dispatcher().executorService().shutdown();
        http.connectionPool().evictAll();
    }

    private void handleEmbeddings(HttpExchange exchange) throws IOException {
        embedApiCalls.incrementAndGet();
        if (embed429Remaining.getAndDecrement() > 0) {
            sendJson(exchange, 429, "{\"error\":\"rate limit exceeded\"}");
            return;
        }
        String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        JsonNode root = objectMapper.readTree(raw);
        JsonNode inputNode = root.path("input");
        List<String> inputs = new ArrayList<>();
        if (inputNode.isArray()) {
            for (JsonNode n : inputNode) {
                inputs.add(n.asText(""));
            }
        } else {
            inputs.add(inputNode.asText(""));
        }

        List<Map<String, Object>> data = new ArrayList<>();
        for (int i = 0; i < inputs.size(); i++) {
            data.add(Map.of("object", "embedding", "index", i, "embedding", fakeVector(inputs.get(i))));
        }
        sendJson(exchange, 200, objectMapper.writeValueAsString(Map.of(
                "object", "list",
                "model", root.path("model").asText("BAAI/bge-m3"),
                "data", data
        )));
    }

    private void handleRerank(HttpExchange exchange) throws IOException {
        rerankApiCalls.incrementAndGet();
        if (rerankFailRemaining.getAndDecrement() > 0) {
            sendJson(exchange, 502, "{\"error\":\"upstream rerank busy\"}");
            return;
        }
        String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        JsonNode root = objectMapper.readTree(raw);
        JsonNode docs = root.path("documents");
        int topN = Math.min(root.path("top_n").asInt(5), docs.size());
        List<Map<String, Object>> results = new ArrayList<>();
        for (int i = 0; i < topN; i++) {
            results.add(Map.of("index", i, "relevance_score", 0.95d - i * 0.05d));
        }
        sendJson(exchange, 200, objectMapper.writeValueAsString(Map.of("results", results)));
    }

    private void handleQdrant(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);

        if ("GET".equalsIgnoreCase(method) && path.equals("/collections/cp_eval_1c")) {
            if (!collectionExists) {
                sendJson(exchange, 404, "{\"status\":\"not_found\"}");
            } else {
                sendJson(exchange, 200, "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":4}}}}}");
            }
            return;
        }
        if ("PUT".equalsIgnoreCase(method) && path.equals("/collections/cp_eval_1c")) {
            collectionExists = true;
            sendJson(exchange, 200, "{\"result\":true}");
            return;
        }
        if ("PUT".equalsIgnoreCase(method) && path.endsWith("/index")) {
            sendJson(exchange, 200, "{\"result\":{\"status\":\"completed\"}}");
            return;
        }
        if ("PUT".equalsIgnoreCase(method) && path.endsWith("/points")) {
            JsonNode points = objectMapper.readTree(body).path("points");
            for (JsonNode p : points) {
                String id = p.path("id").asText();
                JsonNode payload = p.path("payload");
                qdrantPoints.put(id, new StoredQdrantPoint(
                        id,
                        payload.path("repoId").asLong(),
                        payload.path("commitSha").asText(),
                        payload
                ));
            }
            sendJson(exchange, 200, "{\"result\":{\"status\":\"completed\"}}");
            return;
        }
        if ("POST".equalsIgnoreCase(method) && path.endsWith("/points/search")) {
            JsonNode req = objectMapper.readTree(body);
            Long filterRepoId = null;
            String filterCommit = null;
            for (JsonNode cond : req.path("filter").path("must")) {
                String key = cond.path("key").asText();
                if ("repoId".equals(key)) {
                    filterRepoId = cond.path("match").path("value").asLong();
                } else if ("commitSha".equals(key)) {
                    filterCommit = cond.path("match").path("value").asText();
                }
            }
            queriedQdrantRepoIds.add(filterRepoId);
            int limit = req.path("limit").asInt(20);
            List<Map<String, Object>> hits = new ArrayList<>();
            for (StoredQdrantPoint p : qdrantPoints.values()) {
                if (Objects.equals(filterRepoId, p.repoId()) && Objects.equals(filterCommit, p.commitSha())) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", p.id());
                    item.put("score", 0.91d);
                    item.put("payload", objectMapper.convertValue(p.payload(), Map.class));
                    hits.add(item);
                    if (hits.size() >= limit) {
                        break;
                    }
                }
            }
            sendJson(exchange, 200, objectMapper.writeValueAsString(Map.of("result", hits)));
            return;
        }
        sendJson(exchange, 200, "{\"result\":true}");
    }

    private List<Double> fakeVector(String text) {
        double h = Math.abs(text.hashCode() % 100) / 100.0d;
        return List.of(0.5d + h * 0.1d, 0.3d, 0.2d, 0.1d);
    }

    private void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private record StoredQdrantPoint(String id, long repoId, String commitSha, JsonNode payload) {
    }

    /**
     * 离线回环单测专用轻量符号仓储（复用 1B {@link RetrievalAblationPorts.InMemoryKeywordSymbolStore}，不连真实 MySQL）。
     */
    private static final class InMemoryBackedSymbolRepo implements LiveEvalStorageAdapter.SymbolRepository {

        private final RetrievalAblationPorts.InMemoryKeywordSymbolStore store;
        private final Map<String, Integer> syncedCounts = new ConcurrentHashMap<>();

        private InMemoryBackedSymbolRepo(ObjectMapper objectMapper) {
            this.store = new RetrievalAblationPorts.InMemoryKeywordSymbolStore(objectMapper);
        }

        @Override
        public long countByRepoAndCommit(long repoId, String commitSha) {
            return syncedCounts.getOrDefault(repoId + "|" + commitSha, 0);
        }

        @Override
        public int syncRepoCommitSymbols(long repoId, String commitSha, List<CodeSymbol> symbols, boolean forceRebuild) {
            String key = repoId + "|" + commitSha;
            if (!forceRebuild && syncedCounts.getOrDefault(key, 0) == symbols.size()) {
                return 0;
            }
            // 将 symbols 转为 ParsedCodeChunk 写入内存存储（保持 pointId 与 Qdrant AST 完全一致）
            List<com.codepulse.service.parser.ParsedCodeChunk> chunks = symbols.stream()
                    .map(s -> new com.codepulse.service.parser.ParsedCodeChunk(
                            s.getFilePath(),
                            s.getLanguage(),
                            com.codepulse.enums.SymbolType.valueOf(s.getSymbolType()),
                            s.getSymbolName(),
                            s.getQualifiedName(),
                            s.getSignature(),
                            List.of(),
                            List.of(),
                            s.getStartLine(),
                            s.getEndLine(),
                            s.getContent()
                    ))
                    .toList();
            store.indexChunks(repoId, commitSha, chunks);
            syncedCounts.put(key, symbols.size());
            return symbols.size();
        }

        @Override
        public CodeSymbolMapper codeSymbolMapper() {
            return store.asCodeSymbolMapper();
        }

        @Override
        public void close() {
            // no-op
        }
    }
}

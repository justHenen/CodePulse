package com.codepulse.service.retrieval;

import com.codepulse.config.AiProperties;
import com.codepulse.entity.CodeSymbol;
import com.codepulse.exception.BusinessException;
import com.codepulse.mapper.CodeSymbolMapper;
import com.codepulse.service.vector.EmbeddingService;
import com.codepulse.service.vector.QdrantSearchHit;
import com.codepulse.service.vector.QdrantVectorService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * M2 混合检索全链路单元测试（分词、精确符号/BM25、RRF 融合、硅基流动 Rerank 协议与双路编排）。
 */
@ExtendWith(MockitoExtension.class)
class HybridRetrievalAndRerankTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Mock
    private CodeSymbolMapper codeSymbolMapper;

    @Mock
    private EmbeddingService embeddingService;

    @Mock
    private QdrantVectorService qdrantVectorService;

    private HttpServer rerankServer;
    private final List<JsonNode> rerankRequests = new ArrayList<>();
    private final AtomicReference<String> receivedAuthHeader = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        rerankServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        rerankServer.createContext("/v1/rerank", exchange -> {
            receivedAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode reqJson = objectMapper.readTree(reqBody);
            rerankRequests.add(reqJson);

            int docCount = reqJson.path("documents").size();
            StringBuilder results = new StringBuilder("[");
            for (int i = 0; i < docCount; i++) {
                if (i > 0) {
                    results.append(',');
                }
                // 刻意给第 2 条更高相关性得分以验证按 rerankScore 重排生效
                double score = (i == 1) ? 0.9234d : Math.max(0.15d, 0.72d - i * 0.1d);
                results.append("{\"index\":").append(i).append(",\"relevance_score\":").append(score).append('}');
            }
            results.append(']');
            byte[] respBytes = ("{\"id\":\"rr-1\",\"results\":" + results + "}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, respBytes.length);
            exchange.getResponseBody().write(respBytes);
            exchange.close();
        });
        rerankServer.start();
    }

    @AfterEach
    void tearDown() {
        if (rerankServer != null) {
            rerankServer.stop(0);
        }
    }

    @Test
    void shouldTokenizeAnnotationsCamelCaseIdentifiersAndChineseBigrams() {
        QueryTokenizer.ParsedQuery parsed = QueryTokenizer.parseQuery(
                "ApiTokenInterceptor 的 @Transactional 与防重锁 409 如何处理？");

        assertThat(parsed.annotations()).contains("@Transactional");
        assertThat(parsed.exactSymbols()).contains("ApiTokenInterceptor", "Transactional", "409");
        assertThat(parsed.bm25Terms()).contains("api", "token", "interceptor", "transactional", "409", "防重", "重锁");
    }

    @Test
    void shouldRankExactSymbolAndAnnotationHigherWithBm25() {
        KeywordSymbolRetriever retriever = new KeywordSymbolRetriever(codeSymbolMapper, objectMapper);

        CodeSymbol exactMatch = CodeSymbol.builder()
                .pointId("pt-auth")
                .repoId(1L)
                .commitSha("sha1")
                .filePath("src/main/java/com/codepulse/interceptor/ApiTokenInterceptor.java")
                .language("java")
                .symbolType("METHOD")
                .symbolName("preHandle")
                .qualifiedName("com.codepulse.interceptor.ApiTokenInterceptor#preHandle")
                .signature("public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)")
                .annotations("[\"@Override\"]")
                .calledSymbols("[\"extractToken\",\"properties.getApiToken\"]")
                .startLine(45)
                .endLine(68)
                .content("if (expected != null && !expected.isBlank() && expected.equals(token)) return true;")
                .build();

        CodeSymbol noiseDoc = CodeSymbol.builder()
                .pointId("pt-noise")
                .repoId(1L)
                .commitSha("sha1")
                .filePath("src/main/java/com/codepulse/controller/SystemController.java")
                .language("java")
                .symbolType("METHOD")
                .symbolName("health")
                .qualifiedName("com.codepulse.controller.SystemController#health")
                .signature("public Result<Map<String, Object>> health()")
                .annotations("[\"@GetMapping\"]")
                .calledSymbols("[]")
                .startLine(30)
                .endLine(45)
                .content("return Result.ok(Map.of(\"status\", \"UP\"));")
                .build();

        QueryTokenizer.ParsedQuery parsed = QueryTokenizer.parseQuery("ApiTokenInterceptor preHandle token");
        List<RetrievedCodeCandidate> ranked = retriever.rankWithBm25(List.of(noiseDoc, exactMatch), parsed, Map.of("pt-auth", 1), 5);

        assertThat(ranked).isNotEmpty();
        assertThat(ranked.get(0).getPointId()).isEqualTo("pt-auth");
        assertThat(ranked.get(0).getKeywordRank()).isEqualTo(1);
        assertThat(ranked.get(0).getKeywordScore()).isGreaterThan(5.0d);
    }

    @Test
    void shouldBoostDualHitCandidateInRrfFusionAndPreferLongerDbContent() {
        RetrievedCodeCandidate vecOnly = RetrievedCodeCandidate.builder()
                .pointId("pt-vec-1")
                .filePath("A.java")
                .startLine(1)
                .endLine(10)
                .vectorScore(0.91d)
                .vectorRank(1)
                .content("vec only")
                .recallSources(Set.of("VECTOR"))
                .build();

        RetrievedCodeCandidate dualVec = RetrievedCodeCandidate.builder()
                .pointId("pt-dual")
                .filePath("B.java")
                .startLine(10)
                .endLine(40)
                .vectorScore(0.85d)
                .vectorRank(2)
                .content("truncated...")
                .recallSources(Set.of("VECTOR"))
                .build();

        RetrievedCodeCandidate dualKw = RetrievedCodeCandidate.builder()
                .pointId("pt-dual")
                .filePath("B.java")
                .startLine(10)
                .endLine(40)
                .keywordScore(12.5d)
                .keywordRank(1)
                .content("full complete source code from mysql cp_code_symbol table")
                .recallSources(Set.of("KEYWORD"))
                .build();

        List<RetrievedCodeCandidate> fused = RrfFusion.fuse(List.of(vecOnly, dualVec), List.of(dualKw), 60, 10);

        assertThat(fused).hasSize(2);
        assertThat(fused.get(0).getPointId()).isEqualTo("pt-dual");
        assertThat(fused.get(0).getRecallSources()).containsExactlyInAnyOrder("VECTOR", "KEYWORD");
        assertThat(fused.get(0).getContent()).contains("full complete source code");
        assertThat(fused.get(0).getRrfScore()).isGreaterThan(fused.get(1).getRrfScore());
    }

    @Test
    void shouldCallSiliconFlowRerankAndEnforceApiKeyFailClosed() {
        AiProperties props = new AiProperties();
        props.getSiliconflow().setBaseUrl("http://127.0.0.1:" + rerankServer.getAddress().getPort() + "/v1");
        props.getSiliconflow().setApiKey("");

        SiliconFlowRerankService service = new SiliconFlowRerankService(props, new OkHttpClient(), objectMapper);
        List<RetrievedCodeCandidate> candidates = List.of(
                RetrievedCodeCandidate.builder().pointId("p1").filePath("A.java").language("java").symbolType("CLASS")
                        .symbolName("A").startLine(1).endLine(10).content("class A {}").rrfScore(0.03d).build(),
                RetrievedCodeCandidate.builder().pointId("p2").filePath("B.java").language("java").symbolType("METHOD")
                        .symbolName("lock").startLine(20).endLine(45).content("void lock() {}").rrfScore(0.02d).build()
        );

        assertThatThrownBy(() -> service.rerank("分布式锁如何实现", candidates, 2))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(503);

        props.getSiliconflow().setApiKey("sf-test-key");
        List<RetrievedCodeCandidate> reranked = service.rerank("分布式锁如何实现", candidates, 2);

        assertThat(receivedAuthHeader.get()).isEqualTo("Bearer sf-test-key");
        assertThat(rerankRequests).hasSize(1);
        assertThat(rerankRequests.get(0).path("model").asText()).isEqualTo("BAAI/bge-reranker-v2-m3");
        assertThat(reranked).hasSize(2);
        assertThat(reranked.get(0).getPointId()).isEqualTo("p2");
        assertThat(reranked.get(0).getRerankScore()).isEqualTo(0.9234d);
    }

    @Test
    void shouldOrchestrateDualRetrievalRrfAndRerankWithStrictScope() {
        AiProperties props = new AiProperties();
        props.getSiliconflow().setBaseUrl("http://127.0.0.1:" + rerankServer.getAddress().getPort() + "/v1");
        props.getSiliconflow().setApiKey("sf-test-key");

        SiliconFlowRerankService rerankService = new SiliconFlowRerankService(props, new OkHttpClient(), objectMapper);
        KeywordSymbolRetriever keywordRetriever = new KeywordSymbolRetriever(codeSymbolMapper, objectMapper);
        HybridRetrievalService hybridService = new HybridRetrievalService(
                embeddingService, qdrantVectorService, keywordRetriever, rerankService, props, Runnable::run);

        when(embeddingService.embedQuery("buildLockKey 防重锁机制")).thenReturn(new float[]{0.1f, 0.2f});
        when(qdrantVectorService.searchScoped(eq(7L), eq("commit-xyz"), any(), anyInt(), eq("java")))
                .thenReturn(List.of(new QdrantSearchHit(
                        "pt-1", 0.88d, 7L, "owner/repo", "commit-xyz",
                        "src/LockService.java", "java", "METHOD", "executeWithLock",
                        "com.demo.LockService#executeWithLock", "public void executeWithLock()",
                        List.of(), List.of("lock.tryLock"), 15, 40, "lock.tryLock(0, TimeUnit.SECONDS);"
                )));

        CodeSymbol kwSymbol = CodeSymbol.builder()
                .pointId("pt-2")
                .repoId(7L)
                .commitSha("commit-xyz")
                .filePath("src/Pipeline.java")
                .language("java")
                .symbolType("METHOD")
                .symbolName("buildLockKey")
                .qualifiedName("com.demo.Pipeline#buildLockKey")
                .signature("public String buildLockKey()")
                .annotations("[]")
                .calledSymbols("[]")
                .startLine(50)
                .endLine(65)
                .content("// 生成分布式防重锁键\nreturn LOCK_KEY_PREFIX + sha256Hex(repoUrl);")
                .build();
        when(codeSymbolMapper.selectExactSymbolCandidates(eq(7L), eq("commit-xyz"), eq("java"), any(), anyInt()))
                .thenReturn(List.of(kwSymbol));
        when(codeSymbolMapper.selectFulltextCandidates(eq(7L), eq("commit-xyz"), eq("java"), eq("buildLockKey 防重锁机制"), anyInt()))
                .thenReturn(List.of());

        HybridRetrievalService.HybridRetrievalResult result = hybridService.retrieve(7L, "commit-xyz", "buildLockKey 防重锁机制", "java", 5);

        assertThat(result.vectorHitCount()).isEqualTo(1);
        assertThat(result.keywordHitCount()).isEqualTo(1);
        assertThat(result.fusedCandidateCount()).isEqualTo(2);
        assertThat(result.candidates()).hasSize(2);
        assertThat(result.maxRerankScore()).isEqualTo(0.9234d);
        assertThat(result.candidates().get(0).getRerankScore()).isEqualTo(0.9234d);
        assertThat(result.candidates().get(1).getRerankScore()).isLessThan(0.9234d);
    }
}

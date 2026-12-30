package com.codepulse.benchmark.jvm;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.codepulse.config.AiProperties;
import com.codepulse.config.CodePulseProperties;
import com.codepulse.dto.IndexJobEvent;
import com.codepulse.entity.CodeSymbol;
import com.codepulse.entity.IndexJob;
import com.codepulse.entity.RepoProject;
import com.codepulse.enums.IndexJobStage;
import com.codepulse.enums.RepoStatus;
import com.codepulse.exception.BusinessException;
import com.codepulse.mapper.CodeSymbolMapper;
import com.codepulse.mapper.IndexJobMapper;
import com.codepulse.mapper.RepoProjectMapper;
import com.codepulse.service.event.TaskEventService;
import com.codepulse.service.git.CodeHostingProvider;
import com.codepulse.service.git.CodeHostingProviderRegistry;
import com.codepulse.service.git.GitRepositoryService;
import com.codepulse.service.git.HostingHostWhitelistValidator;
import com.codepulse.service.index.RepoIndexPipelineService;
import com.codepulse.service.parser.GenericCodeSplitter;
import com.codepulse.service.parser.JavaAstCodeParser;
import com.codepulse.service.parser.ParsedCodeChunk;
import com.codepulse.service.parser.RepositoryCodeParser;
import com.codepulse.service.queue.JobLeaseHeartbeatManager;
import com.codepulse.service.queue.PersistentJobQueueService;
import com.codepulse.service.retrieval.RetrievalCacheService;
import com.codepulse.service.review.GitHubPrClient;
import com.codepulse.service.vector.CodeVectorPoint;
import com.codepulse.service.vector.EmbeddingService;
import com.codepulse.service.vector.QdrantVectorService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * 生产级索引管道 JVM 性能实验驱动器（零 Mockito、无历史结果持有）。
 * <p>
 * 直接调用生产 {@link RepoIndexPipelineService#executeClaimedJob(IndexJob)}、
 * {@link RepositoryCodeParser}、{@link JavaAstCodeParser}、{@link GenericCodeSplitter}
 * 与 {@link ParsedCodeChunk#buildEmbeddingText(int)}，仅在外部 IO 边界（Git 克隆、Embedding API、
 * Qdrant HTTP、MySQL Mapper、Redis 缓存与 SSE）替换为零历史持有的轻量内存端口：
 * <ul>
 *     <li>Embedding 端口：严格按批次 16 处理，每条切片分配独立确定性 1024 维 {@code float[]}；</li>
 *     <li>Qdrant 端口：严格按每 64 批构造与生产一致的 JSON Payload 并由真实 {@link ObjectMapper} 序列化后消费丢弃；</li>
 *     <li>MySQL 端口：接收生产代码按 200 批切分的 {@link CodeSymbol} 实体列表，校验消费后立即丢弃；</li>
 *     <li>支持线程安全并发执行（T5 双 Worker 共享同一生产服务实例）。</li>
 * </ul>
 */
public final class BenchmarkPipelineHarness implements AutoCloseable {

    /**
     * 生产 BGE-M3 默认向量维度。
     */
    public static final int VECTOR_DIM = 1024;

    /**
     * 生产 Embedding 批次大小。
     */
    public static final int EMBEDDING_BATCH_SIZE = 16;

    /**
     * 生产 Embedding 最大字符数上限。
     */
    public static final int EMBEDDING_MAX_CHARS = 4000;

    /**
     * 生产 Qdrant Upsert 批次大小。
     */
    public static final int QDRANT_UPSERT_BATCH_SIZE = 64;

    /**
     * 生产 Qdrant 批量取回旧向量批次大小。
     */
    public static final int QDRANT_RETRIEVE_BATCH_SIZE = 200;

    /**
     * 生产 Qdrant Payload 正文截断上限。
     */
    public static final int QDRANT_MAX_PAYLOAD_CONTENT_CHARS = 8000;

    /**
     * 生产 MySQL 符号表批量写入上限。
     */
    public static final int MYSQL_INSERT_BATCH_SIZE = 200;

    private static volatile boolean mybatisInitialized = false;

    private final ObjectMapper objectMapper;
    private final CodePulseProperties codePulseProperties;
    private final AiProperties aiProperties;
    private final JobLeaseHeartbeatManager heartbeatManager;
    private final RepoIndexPipelineService pipelineService;
    private final ThreadLocal<TaskExecutionContext> currentContext = new ThreadLocal<>();
    private final AtomicLong blackholeSink = new AtomicLong(0L);

    /**
     * 构造索引管道实验驱动器（保持 2A/2B 默认 64 批 {@code writeValueAsBytes} 模拟口径不变）。
     *
     * @param maxFilesLimit 解析器允许的最大文件数上限（真实三仓默认 2000，合成 L/XL 专用调高）
     */
    public BenchmarkPipelineHarness(int maxFilesLimit) {
        this(maxFilesLimit, null);
    }

    /**
     * 构造可替换 Qdrant Upsert 序列化执行器的索引管道实验驱动器（供 2C P0 大负载端到端对照复用）。
     *
     * @param maxFilesLimit        解析器允许的最大文件数上限
     * @param customQdrantExecutor 可选自定义 Qdrant Upsert 执行器；为 {@code null} 时沿用 2A/2B 基线实现
     */
    BenchmarkPipelineHarness(int maxFilesLimit, QdrantUpsertExecutor customQdrantExecutor) {
        ensureMyBatisPlusMetadataInitialized();

        this.objectMapper = new ObjectMapper();
        this.codePulseProperties = new CodePulseProperties();
        this.codePulseProperties.getGithub().setMaxFiles(maxFilesLimit);
        // 拉长心跳间隔并在 close() 关闭调度器，避免空转线程影响计时
        this.codePulseProperties.getQueue().setHeartbeatIntervalMs(3_600_000L);

        this.aiProperties = new AiProperties();
        this.aiProperties.getSiliconflow().setEmbeddingBatchSize(EMBEDDING_BATCH_SIZE);
        this.aiProperties.getSiliconflow().setEmbeddingMaxChars(EMBEDDING_MAX_CHARS);

        RepoProjectMapper repoProjectMapper = createRepoProjectMapperProxy();
        IndexJobMapper indexJobMapper = createIndexJobMapperProxy();
        CodeSymbolMapper codeSymbolMapper = createCodeSymbolMapperProxy();

        TransactionTemplate txTemplate = new DirectTransactionTemplate();
        PersistentJobQueueService queueService = new PersistentJobQueueService(
                null, indexJobMapper, null, repoProjectMapper, codePulseProperties);
        this.heartbeatManager = new JobLeaseHeartbeatManager(
                indexJobMapper, null, repoProjectMapper, txTemplate, null, null, codePulseProperties);

        HostingHostWhitelistValidator offlineWhitelist = new OfflineHostingWhitelistValidator(codePulseProperties);
        CodeHostingProvider localProvider = new LocalCorpusHostingProvider();
        CodeHostingProviderRegistry registry = new CodeHostingProviderRegistry(
                offlineWhitelist, List.of(localProvider));

        RepositoryCodeParser countingParser = new CountingRepositoryCodeParser(
                codePulseProperties, new JavaAstCodeParser(), new GenericCodeSplitter());
        EmbeddingService embeddingService = new DeterministicEmbeddingService(aiProperties);
        QdrantVectorService qdrantVectorService = new SerializingQdrantVectorService(
                aiProperties, objectMapper, customQdrantExecutor);
        RetrievalCacheService retrievalCacheService = new NoOpRetrievalCacheService(objectMapper);
        TaskEventService taskEventService = new NoOpTaskEventService(objectMapper);

        this.pipelineService = new RepoIndexPipelineService(
                queueService,
                heartbeatManager,
                txTemplate,
                repoProjectMapper,
                indexJobMapper,
                codeSymbolMapper,
                registry,
                countingParser,
                embeddingService,
                qdrantVectorService,
                retrievalCacheService,
                taskEventService,
                aiProperties,
                codePulseProperties,
                objectMapper
        );
    }

    /**
     * 在测量循环外准备旧版本指纹快照（与生产 SQL 投影一致，不持有 {@code content} 正文），
     * 用于 T3 真实双 Commit 复用或 T4 受控复用率实验。
     *
     * @param corpusDir     旧版本语料目录
     * @param repoId        仓库 ID
     * @param oldCommitSha  旧 Commit SHA
     * @param maxFilesLimit 最大文件数上限
     * @return 不可变旧版本指纹快照
     */
    public static OldVersionSnapshot prepareOldVersionSnapshot(Path corpusDir,
                                                               long repoId,
                                                               String oldCommitSha,
                                                               int maxFilesLimit) {
        CodePulseProperties props = new CodePulseProperties();
        props.getGithub().setMaxFiles(maxFilesLimit);
        RepositoryCodeParser parser = new RepositoryCodeParser(props, new JavaAstCodeParser(), new GenericCodeSplitter());
        RepositoryCodeParser.RepoParseResult parsed = parser.parseRepository(corpusDir);
        ObjectMapper mapper = new ObjectMapper();

        List<CodeSymbol> projectedSymbols = new ArrayList<>(parsed.chunks().size());
        Map<String, Long> pointIdToSeed = new LinkedHashMap<>(parsed.chunks().size());
        for (int i = 0; i < parsed.chunks().size(); i++) {
            ParsedCodeChunk chunk = parsed.chunks().get(i);
            String pointId = deterministicPointId(repoId, oldCommitSha, chunk, i);
            String content = chunk.content() == null ? "" : chunk.content();
            String contentHash = sha256Hex(content);
            CodeSymbol projected = CodeSymbol.builder()
                    .pointId(pointId)
                    .filePath(truncate(chunk.filePath(), 512))
                    .symbolType(chunk.symbolType().name())
                    .qualifiedName(truncate(chunk.qualifiedName(), 512))
                    .signature(truncate(chunk.signature(), 1024))
                    .annotations(toBoundedJsonArray(mapper, chunk.annotations(), 1024))
                    .contentHash(contentHash)
                    .build();
            projectedSymbols.add(projected);
            String embeddingText = chunk.buildEmbeddingText(EMBEDDING_MAX_CHARS);
            pointIdToSeed.put(pointId, fnv1a64(embeddingText));
        }
        return new OldVersionSnapshot(
                oldCommitSha,
                Collections.unmodifiableList(projectedSymbols),
                Collections.unmodifiableMap(pointIdToSeed)
        );
    }

    /**
     * 基于已有旧版本快照按精确比例截取受控复用子集（供 T4 0/50/90/99/100% 复用率实验使用）。
     *
     * @param fullSnapshot 全量基线快照
     * @param reusePercent 目标复用百分比（0-100）
     * @return 受控复用子集快照
     */
    public static OldVersionSnapshot sliceControlledReuseSnapshot(OldVersionSnapshot fullSnapshot, int reusePercent) {
        if (reusePercent <= 0 || fullSnapshot == null || fullSnapshot.oldSymbols().isEmpty()) {
            return OldVersionSnapshot.empty();
        }
        int total = fullSnapshot.oldSymbols().size();
        int keepCount = (reusePercent >= 100) ? total : (int) Math.round(total * (reusePercent / 100.0d));
        keepCount = Math.max(0, Math.min(total, keepCount));
        if (keepCount == 0) {
            return OldVersionSnapshot.empty();
        }
        List<CodeSymbol> subSymbols = List.copyOf(fullSnapshot.oldSymbols().subList(0, keepCount));
        Map<String, Long> subSeeds = new LinkedHashMap<>(keepCount);
        for (CodeSymbol sym : subSymbols) {
            Long seed = fullSnapshot.pointIdToVectorSeed().get(sym.getPointId());
            if (seed != null) {
                subSeeds.put(sym.getPointId(), seed);
            }
        }
        return new OldVersionSnapshot(
                fullSnapshot.oldCommitSha(),
                subSymbols,
                Collections.unmodifiableMap(subSeeds)
        );
    }

    /**
     * 执行单次完整的生产索引管道任务并返回精确执行指标。
     *
     * @param request 单次索引任务参数
     * @return 单次索引任务统计结果
     */
    public TaskRunMetrics runSingleIndexTask(TaskRunRequest request) {
        TaskExecutionContext ctx = new TaskExecutionContext(request);
        currentContext.set(ctx);
        try {
            IndexJob job = IndexJob.builder()
                    .id(request.jobPk())
                    .jobId(request.jobId())
                    .repoId(request.repoId())
                    .targetRef("main")
                    .commitSha(request.targetCommitSha())
                    .forceRebuild(request.forceRebuild())
                    .activateVersion(true)
                    .stage(IndexJobStage.CLONING.name())
                    .workerId("bench-worker-" + Thread.currentThread().threadId())
                    .fenceToken(1L)
                    .attemptCount(1)
                    .build();
            ctx.claimedJob = job;
            pipelineService.executeClaimedJob(job);
            if (!ctx.completed) {
                throw new IllegalStateException("索引任务未正常进入 COMPLETED 终态: jobId=" + request.jobId()
                        + ", lastError=" + ctx.lastError);
            }
            return ctx.toMetrics();
        } finally {
            currentContext.remove();
        }
    }

    /**
     * 返回黑洞消费累计值（防止 JIT 死代码消除）。
     *
     * @return 黑洞累计值
     */
    public long getBlackholeSink() {
        return blackholeSink.get();
    }

    /**
     * 为单条切片文本生成独立且确定性的 1024 维归一化浮点向量。
     *
     * @param text 切片文本
     * @return 独立分配的 {@code float[1024]}
     */
    public static float[] deterministicVectorFromText(String text) {
        return deterministicVectorFromSeed(fnv1a64(text == null ? "" : text));
    }

    /**
     * 基于 64 位确定性种子生成独立的 1024 维单位向量。
     *
     * @param seed 确定性种子
     * @return 独立分配的 {@code float[1024]}
     */
    public static float[] deterministicVectorFromSeed(long seed) {
        float[] vec = new float[VECTOR_DIM];
        long z = seed;
        double sumSq = 0.0d;
        for (int i = 0; i < VECTOR_DIM; i++) {
            z += 0x9E3779B97F4A7C15L;
            long x = z;
            x = (x ^ (x >>> 30)) * 0xBF58476D1CE4E5B9L;
            x = (x ^ (x >>> 27)) * 0x94D049BB133111EBL;
            x = x ^ (x >>> 31);
            // 映射到 [-1.0, 1.0]
            float val = ((x >>> 40) / 8388608.0f) - 1.0f;
            vec[i] = val;
            sumSq += (double) val * val;
        }
        float invNorm = sumSq > 0.0d ? (float) (1.0d / Math.sqrt(sumSq)) : 1.0f;
        for (int i = 0; i < VECTOR_DIM; i++) {
            vec[i] *= invNorm;
        }
        return vec;
    }

    /**
     * 零分配计算 {@link ParsedCodeChunk#buildEmbeddingText(int)} 的精确字符长度，用于统计而不污染堆分配。
     *
     * @param chunk    代码切片
     * @param maxChars 最大字符数上限
     * @return 精确字符数
     */
    public static int computeEmbeddingTextLength(ParsedCodeChunk chunk, int maxChars) {
        int limit = Math.max(512, maxChars);
        int len = 0;
        // "File: " + filePath + " [L" + startLine + "-L" + endLine + "]\n"
        len += 6 + safeLen(chunk.filePath()) + 3 + intChars(chunk.startLine()) + 2 + intChars(chunk.endLine()) + 2;
        // "Language: " + language + " | Type: " + symbolType.name() + '\n'
        len += 10 + safeLen(chunk.language()) + 9 + chunk.symbolType().name().length() + 1;
        if (chunk.qualifiedName() != null && !chunk.qualifiedName().isBlank()) {
            len += 8 + chunk.qualifiedName().length() + 1;
        }
        if (chunk.signature() != null && !chunk.signature().isBlank()) {
            len += 11 + chunk.signature().length() + 1;
        }
        if (chunk.annotations() != null && !chunk.annotations().isEmpty()) {
            len += 13 + joinedLen(chunk.annotations()) + 1;
        }
        if (chunk.calledSymbols() != null && !chunk.calledSymbols().isEmpty()) {
            len += 7 + joinedLen(chunk.calledSymbols()) + 1;
        }
        // "---\n"
        len += 4;
        if (chunk.content() != null) {
            len += chunk.content().length();
        }
        return Math.min(len, limit);
    }

    @Override
    public void close() {
        heartbeatManager.shutdownScheduler();
    }

    private static synchronized void ensureMyBatisPlusMetadataInitialized() {
        if (mybatisInitialized) {
            return;
        }
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, RepoProject.class);
        TableInfoHelper.initTableInfo(assistant, IndexJob.class);
        TableInfoHelper.initTableInfo(assistant, CodeSymbol.class);
        mybatisInitialized = true;
    }

    private RepoProjectMapper createRepoProjectMapperProxy() {
        return (RepoProjectMapper) Proxy.newProxyInstance(
                RepoProjectMapper.class.getClassLoader(),
                new Class<?>[]{RepoProjectMapper.class},
                (proxy, method, args) -> {
                    TaskExecutionContext ctx = currentContext.get();
                    String name = method.getName();
                    if ("selectById".equals(name) || "selectByIdForUpdate".equals(name)) {
                        return ctx == null ? null : ctx.repoProject;
                    }
                    if ("update".equals(name) || "updateById".equals(name) || "insert".equals(name)) {
                        return 1;
                    }
                    return defaultReturnValue(method.getReturnType());
                }
        );
    }

    private IndexJobMapper createIndexJobMapperProxy() {
        return (IndexJobMapper) Proxy.newProxyInstance(
                IndexJobMapper.class.getClassLoader(),
                new Class<?>[]{IndexJobMapper.class},
                (proxy, method, args) -> {
                    TaskExecutionContext ctx = currentContext.get();
                    String name = method.getName();
                    if ("selectByJobIdForUpdate".equals(name)) {
                        return ctx == null ? null : ctx.claimedJob;
                    }
                    if ("updateStageWithFence".equals(name)) {
                        return 1;
                    }
                    if ("markCompletedWithFence".equals(name)) {
                        if (ctx != null) {
                            ctx.completed = true;
                        }
                        return 1;
                    }
                    if ("markFailedWithFence".equals(name)) {
                        if (ctx != null && args != null && args.length >= 3) {
                            ctx.lastError = String.valueOf(args[2]);
                        }
                        return 1;
                    }
                    if ("countOtherActiveActivatingJobs".equals(name)) {
                        return 0L;
                    }
                    return defaultReturnValue(method.getReturnType());
                }
        );
    }

    @SuppressWarnings("unchecked")
    private CodeSymbolMapper createCodeSymbolMapperProxy() {
        return (CodeSymbolMapper) Proxy.newProxyInstance(
                CodeSymbolMapper.class.getClassLoader(),
                new Class<?>[]{CodeSymbolMapper.class},
                (proxy, method, args) -> {
                    TaskExecutionContext ctx = currentContext.get();
                    String name = method.getName();
                    if ("countByRepoAndCommit".equals(name)) {
                        return 0L;
                    }
                    if ("selectList".equals(name)) {
                        if (ctx == null || ctx.request.oldVersionSnapshot() == null) {
                            return List.of();
                        }
                        return ctx.request.oldVersionSnapshot().oldSymbols();
                    }
                    if ("insertBatch".equals(name)) {
                        List<CodeSymbol> batch = (List<CodeSymbol>) args[0];
                        if (batch != null && ctx != null) {
                            if (batch.size() > MYSQL_INSERT_BATCH_SIZE) {
                                throw new IllegalStateException("MySQL insertBatch 超出 200 批上限: " + batch.size());
                            }
                            ctx.mysqlBatches++;
                            ctx.mysqlRows += batch.size();
                            long checksum = 0L;
                            for (CodeSymbol sym : batch) {
                                checksum += safeLen(sym.getPointId()) + safeLen(sym.getContentHash())
                                        + safeLen(sym.getContent());
                                if (ctx.request.captureVerificationSamples() && ctx.capturedPointIds.size() < 200) {
                                    ctx.capturedPointIds.add(sym.getPointId());
                                    ctx.capturedContentHashes.add(sym.getContentHash());
                                }
                            }
                            blackholeSink.addAndGet(checksum);
                        }
                        return batch == null ? 0 : batch.size();
                    }
                    if ("delete".equals(name)) {
                        return 0;
                    }
                    return defaultReturnValue(method.getReturnType());
                }
        );
    }

    private static Object defaultReturnValue(Class<?> returnType) {
        if (returnType == void.class) {
            return null;
        }
        if (returnType == boolean.class) {
            return false;
        }
        if (returnType == int.class) {
            return 0;
        }
        if (returnType == long.class) {
            return 0L;
        }
        if (returnType == double.class) {
            return 0.0d;
        }
        return null;
    }

    private final class DirectTransactionTemplate extends TransactionTemplate {
        @Override
        public <T> T execute(TransactionCallback<T> action) {
            return action.doInTransaction(null);
        }

        @Override
        public void executeWithoutResult(Consumer<TransactionStatus> action) {
            action.accept(null);
        }
    }

    private static final class OfflineHostingWhitelistValidator extends HostingHostWhitelistValidator {
        private static final byte[] GITHUB_LITERAL_IPV4 = new byte[]{(byte) 140, 82, 121, 4};

        OfflineHostingWhitelistValidator(CodePulseProperties properties) {
            super(properties);
        }

        @Override
        protected InetAddress[] resolveAddresses(String host) throws UnknownHostException {
            // 离线基准测试绝不触发真实 DNS 网络请求，直接返回公网字面量地址通过防 SSRF 校验
            return new InetAddress[]{InetAddress.getByAddress(host, GITHUB_LITERAL_IPV4)};
        }
    }

    private final class LocalCorpusHostingProvider implements CodeHostingProvider {
        @Override
        public String platformId() {
            return "github";
        }

        @Override
        public ParsedRepoRef parseAndValidateRepoUrl(String repoUrl) {
            TaskExecutionContext ctx = currentContext.get();
            String repoKey = ctx != null ? ctx.repoProject.getRepoKey() : "benchmark/repo";
            String[] parts = repoKey.split("/", 2);
            String owner = parts.length > 0 ? parts[0] : "benchmark";
            String repo = parts.length > 1 ? parts[1] : "repo";
            return new ParsedRepoRef(
                    "github", "github.com", "https://api.github.com",
                    owner, repo, repoKey, repoUrl, repoUrl + ".git");
        }

        @Override
        public ParsedPrRef parseAndValidatePrUrl(String prUrl) {
            throw new UnsupportedOperationException("基准测试不使用 PR 拉取");
        }

        @Override
        public String validateOptionalRef(String rawRef) {
            return rawRef == null ? "main" : rawRef;
        }

        @Override
        public GitRepositoryService.RemoteHeadInfo resolveRemoteHead(ParsedRepoRef repo, String optionalRef) {
            TaskExecutionContext ctx = currentContext.get();
            String sha = ctx != null ? ctx.request.targetCommitSha() : "00000000";
            return new GitRepositoryService.RemoteHeadInfo("main", sha);
        }

        @Override
        public GitRepositoryService.ClonedRepoResult shallowClone(ParsedRepoRef repo, String targetRef, String jobId) {
            TaskExecutionContext ctx = currentContext.get();
            if (ctx == null) {
                throw new IllegalStateException("缺少基准执行上下文");
            }
            return new GitRepositoryService.ClonedRepoResult(
                    ctx.request.corpusDir(), "main", ctx.request.targetCommitSha());
        }

        @Override
        public void cleanupCloneDir(Path localDir) {
            // 基准测试复用预提取语料目录，绝不删除
        }

        @Override
        public GitHubPrClient.GitHubPrData fetchPullRequest(ParsedPrRef pr) {
            throw new UnsupportedOperationException("基准测试不使用 PR 拉取");
        }
    }

    private final class CountingRepositoryCodeParser extends RepositoryCodeParser {
        CountingRepositoryCodeParser(CodePulseProperties properties,
                                     JavaAstCodeParser javaAstCodeParser,
                                     GenericCodeSplitter genericCodeSplitter) {
            super(properties, javaAstCodeParser, genericCodeSplitter);
        }

        @Override
        public RepoParseResult parseRepository(Path repoRoot) {
            RepoParseResult result = super.parseRepository(repoRoot);
            TaskExecutionContext ctx = currentContext.get();
            if (ctx != null) {
                ctx.fileCount = result.includedFiles().size();
                ctx.chunkCount = result.chunks().size();
                long builtChars = 0L;
                for (ParsedCodeChunk chunk : result.chunks()) {
                    builtChars += computeEmbeddingTextLength(chunk, EMBEDDING_MAX_CHARS);
                }
                ctx.embeddingTextBuiltCount = result.chunks().size();
                ctx.embeddingTextBuiltChars = builtChars;
            }
            return result;
        }
    }

    private final class DeterministicEmbeddingService extends EmbeddingService {
        DeterministicEmbeddingService(AiProperties aiProperties) {
            super(aiProperties, null);
        }

        @Override
        public List<float[]> embedTexts(List<String> texts, IntConsumer progressCallback) {
            if (texts == null || texts.isEmpty()) {
                return List.of();
            }
            TaskExecutionContext ctx = currentContext.get();
            int batchSize = Math.max(1, Math.min(64, aiProperties.getSiliconflow().getEmbeddingBatchSize()));
            int maxChars = Math.max(512, aiProperties.getSiliconflow().getEmbeddingMaxChars());

            List<float[]> vectors = new ArrayList<>(texts.size());
            int total = texts.size();
            for (int start = 0; start < total; start += batchSize) {
                int end = Math.min(total, start + batchSize);
                if (ctx != null) {
                    ctx.embeddingBatches++;
                }
                for (int i = start; i < end; i++) {
                    String raw = texts.get(i);
                    String safeText = (raw == null || raw.isBlank()) ? " " : raw;
                    if (safeText.length() > maxChars) {
                        safeText = safeText.substring(0, maxChars);
                    }
                    if (ctx != null) {
                        ctx.embeddedChunkCount++;
                        ctx.embeddedChars += safeText.length();
                    }
                    float[] vec = deterministicVectorFromText(safeText);
                    if (ctx != null && ctx.request.captureVerificationSamples() && ctx.capturedVectorSamples.size() < 16) {
                        ctx.capturedVectorSamples.add(vec.clone());
                    }
                    vectors.add(vec);
                }
                if (progressCallback != null) {
                    progressCallback.accept(vectors.size());
                }
            }
            return vectors;
        }
    }

    private final class SerializingQdrantVectorService extends QdrantVectorService {
        private final ObjectMapper mapper;
        private final QdrantUpsertExecutor customExecutor;

        SerializingQdrantVectorService(AiProperties aiProperties,
                                       ObjectMapper objectMapper,
                                       QdrantUpsertExecutor customExecutor) {
            super(aiProperties, null, objectMapper);
            this.mapper = objectMapper;
            this.customExecutor = customExecutor;
        }

        @Override
        public void upsertPoints(List<CodeVectorPoint> points) {
            if (points == null || points.isEmpty()) {
                return;
            }
            TaskExecutionContext ctx = currentContext.get();
            if (customExecutor != null) {
                QdrantUpsertStats stats = customExecutor.execute(mapper, points);
                blackholeSink.addAndGet(stats.checksum());
                if (ctx != null) {
                    ctx.qdrantBatches += stats.batches();
                    ctx.qdrantSerializedBytes += stats.serializedBytes();
                }
                return;
            }
            for (int start = 0; start < points.size(); start += QDRANT_UPSERT_BATCH_SIZE) {
                int end = Math.min(points.size(), start + QDRANT_UPSERT_BATCH_SIZE);
                List<Map<String, Object>> batchPayload = new ArrayList<>(end - start);
                for (int i = start; i < end; i++) {
                    CodeVectorPoint p = points.get(i);
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("repoId", p.repoId());
                    payload.put("repoKey", p.repoKey());
                    payload.put("commitSha", p.commitSha());
                    payload.put("filePath", p.filePath());
                    payload.put("language", p.language());
                    payload.put("symbolType", p.symbolType());
                    payload.put("symbolName", p.symbolName());
                    payload.put("qualifiedName", p.qualifiedName());
                    payload.put("signature", p.signature());
                    payload.put("annotations", p.annotations());
                    payload.put("calledSymbols", p.calledSymbols());
                    payload.put("startLine", p.startLine());
                    payload.put("endLine", p.endLine());
                    payload.put("content", truncate(p.content(), QDRANT_MAX_PAYLOAD_CONTENT_CHARS));

                    Map<String, Object> pointObj = new LinkedHashMap<>();
                    pointObj.put("id", p.pointId());
                    pointObj.put("vector", p.vector());
                    pointObj.put("payload", payload);
                    batchPayload.add(pointObj);
                }
                Map<String, Object> bodyMap = Map.of("points", batchPayload);
                try {
                    byte[] serialized = mapper.writeValueAsBytes(bodyMap);
                    long sinkDelta = serialized.length
                            + (serialized.length > 0 ? serialized[0] + serialized[serialized.length - 1] : 0L);
                    blackholeSink.addAndGet(sinkDelta);
                    if (ctx != null) {
                        ctx.qdrantBatches++;
                        ctx.qdrantSerializedBytes += serialized.length;
                    }
                } catch (JsonProcessingException ex) {
                    throw new IllegalStateException("Qdrant 模拟批次 JSON 序列化失败", ex);
                }
            }
        }

        @Override
        public Map<String, float[]> retrieveVectorsByPointIds(List<String> pointIds) {
            if (pointIds == null || pointIds.isEmpty()) {
                return Map.of();
            }
            TaskExecutionContext ctx = currentContext.get();
            if (ctx != null && ctx.request.simulateRetrieveFailure()) {
                throw new BusinessException(502, "模拟 Qdrant 批量取回旧向量瞬态故障");
            }
            OldVersionSnapshot snapshot = ctx == null ? null : ctx.request.oldVersionSnapshot();
            if (snapshot == null || snapshot.pointIdToVectorSeed().isEmpty()) {
                return Map.of();
            }
            Map<String, float[]> result = new LinkedHashMap<>(pointIds.size());
            for (int start = 0; start < pointIds.size(); start += QDRANT_RETRIEVE_BATCH_SIZE) {
                int end = Math.min(pointIds.size(), start + QDRANT_RETRIEVE_BATCH_SIZE);
                for (int i = start; i < end; i++) {
                    String pid = pointIds.get(i);
                    Long seed = snapshot.pointIdToVectorSeed().get(pid);
                    if (seed != null) {
                        result.put(pid, deterministicVectorFromSeed(seed));
                    }
                }
            }
            if (ctx != null) {
                ctx.reusedChunkCount = result.size();
            }
            return result;
        }

        @Override
        public void deleteByRepoAndCommit(Long repoId, String commitSha) {
            blackholeSink.incrementAndGet();
        }

        @Override
        public void deleteByPointIds(List<String> pointIds) {
            if (pointIds != null) {
                blackholeSink.addAndGet(pointIds.size());
            }
        }
    }

    private final class NoOpRetrievalCacheService extends RetrievalCacheService {
        NoOpRetrievalCacheService(ObjectMapper objectMapper) {
            super(null, null, objectMapper);
        }

        @Override
        public void bumpIndexVersion(Long repoId, String commitSha) {
            blackholeSink.incrementAndGet();
        }
    }

    private final class NoOpTaskEventService extends TaskEventService {
        NoOpTaskEventService(ObjectMapper objectMapper) {
            super(null, objectMapper);
        }

        @Override
        public void publish(IndexJobEvent event) {
            if (event != null) {
                blackholeSink.addAndGet(event.getProgress());
            }
        }
    }

    private static final class TaskExecutionContext {
        final TaskRunRequest request;
        final RepoProject repoProject;
        IndexJob claimedJob;
        boolean completed;
        String lastError = "";
        int fileCount;
        int chunkCount;
        long embeddingTextBuiltCount;
        long embeddingTextBuiltChars;
        long reusedChunkCount;
        long embeddedChunkCount;
        long embeddedChars;
        long embeddingBatches;
        long qdrantBatches;
        long qdrantSerializedBytes;
        long mysqlBatches;
        long mysqlRows;
        final List<String> capturedPointIds = new ArrayList<>();
        final List<String> capturedContentHashes = new ArrayList<>();
        final List<float[]> capturedVectorSamples = new ArrayList<>();

        TaskExecutionContext(TaskRunRequest request) {
            this.request = request;
            String oldSha = (request.oldVersionSnapshot() == null) ? "" : request.oldVersionSnapshot().oldCommitSha();
            this.repoProject = RepoProject.builder()
                    .id(request.repoId())
                    .repoKey(request.repoKey())
                    .repoUrl("https://github.com/" + request.repoKey())
                    .defaultBranch("main")
                    .activeCommitSha(oldSha)
                    .activeIndexJobId(Math.max(0L, request.jobPk() - 1L))
                    .status(oldSha.isBlank() ? RepoStatus.PENDING.name() : RepoStatus.READY.name())
                    .build();
        }

        TaskRunMetrics toMetrics() {
            // 当 retrieveVectorsByPointIds 抛异常并平滑回退为全量向量化时，实际复用数应为 0
            long effectiveReused = Math.max(0L, chunkCount - embeddedChunkCount);
            return new TaskRunMetrics(
                    fileCount,
                    chunkCount,
                    embeddingTextBuiltCount,
                    embeddingTextBuiltChars,
                    effectiveReused,
                    embeddedChunkCount,
                    embeddedChars,
                    embeddingBatches,
                    qdrantBatches,
                    qdrantSerializedBytes,
                    mysqlBatches,
                    mysqlRows,
                    List.copyOf(capturedPointIds),
                    List.copyOf(capturedContentHashes),
                    List.copyOf(capturedVectorSamples)
            );
        }
    }

    private static String deterministicPointId(Long repoId, String commitSha, ParsedCodeChunk chunk, int ordinal) {
        String seed = repoId + "|" + commitSha + "|" + chunk.filePath() + "|"
                + chunk.startLine() + "|" + chunk.endLine() + "|"
                + chunk.symbolType().name() + "|" + chunk.qualifiedName() + "|" + ordinal;
        return UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static String toBoundedJsonArray(ObjectMapper mapper, List<String> items, int maxLen) {
        if (items == null || items.isEmpty()) {
            return "[]";
        }
        List<String> bounded = new ArrayList<>();
        for (String item : items) {
            if (item == null || item.isBlank()) {
                continue;
            }
            bounded.add(item);
            String candidate = writeJsonQuietly(mapper, bounded);
            if (candidate.length() > maxLen) {
                bounded.remove(bounded.size() - 1);
                break;
            }
        }
        return writeJsonQuietly(mapper, bounded);
    }

    private static String writeJsonQuietly(ObjectMapper mapper, Object obj) {
        try {
            return mapper.writeValueAsString(obj);
        } catch (JsonProcessingException ex) {
            return "[]";
        }
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JDK 缺少 SHA-256 实现", ex);
        }
    }

    private static long fnv1a64(String text) {
        long hash = 0xcbf29ce484222325L;
        for (int i = 0; i < text.length(); i++) {
            hash ^= text.charAt(i);
            hash *= 0x100000001b3L;
        }
        return hash;
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) {
            return "";
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    private static int safeLen(String s) {
        return s == null ? 0 : s.length();
    }

    private static int intChars(int value) {
        if (value < 0) {
            return Integer.toString(value).length();
        }
        if (value < 10) return 1;
        if (value < 100) return 2;
        if (value < 1000) return 3;
        if (value < 10000) return 4;
        if (value < 100000) return 5;
        return Integer.toString(value).length();
    }

    private static int joinedLen(List<String> items) {
        int len = 0;
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                len += 2; // ", "
            }
            String item = items.get(i);
            len += item == null ? 4 : item.length();
        }
        return len;
    }

    /**
     * 预置旧版本指纹与向量种子快照（准备于测量外，不计入单次实验耗时）。
     */
    public record OldVersionSnapshot(
            String oldCommitSha,
            List<CodeSymbol> oldSymbols,
            Map<String, Long> pointIdToVectorSeed
    ) {
        /**
         * 返回空旧版本快照（用于全量冷构建）。
         */
        public static OldVersionSnapshot empty() {
            return new OldVersionSnapshot("", List.of(), Map.of());
        }
    }

    /**
     * 单次索引任务输入请求。
     */
    public record TaskRunRequest(
            long repoId,
            String repoKey,
            long jobPk,
            String jobId,
            Path corpusDir,
            String targetCommitSha,
            boolean forceRebuild,
            OldVersionSnapshot oldVersionSnapshot,
            boolean simulateRetrieveFailure,
            boolean captureVerificationSamples
    ) {
    }

    /**
     * 可选 Qdrant Upsert 序列化执行器（供 2C P0 端到端对照注入真实新旧 {@code RequestBody} 路径）。
     */
    @FunctionalInterface
    interface QdrantUpsertExecutor {
        QdrantUpsertStats execute(ObjectMapper objectMapper, List<CodeVectorPoint> points);
    }

    /**
     * 自定义 Qdrant Upsert 执行器统计输出。
     */
    record QdrantUpsertStats(long batches, long serializedBytes, long checksum) {
    }

    /**
     * 单次索引任务输出指标。
     */
    public record TaskRunMetrics(
            int fileCount,
            int chunkCount,
            long embeddingTextBuiltCount,
            long embeddingTextBuiltChars,
            long reusedChunkCount,
            long embeddedChunkCount,
            long embeddedChars,
            long embeddingBatches,
            long qdrantBatches,
            long qdrantSerializedBytes,
            long mysqlBatches,
            long mysqlRows,
            List<String> capturedPointIds,
            List<String> capturedContentHashes,
            List<float[]> capturedVectorSamples
    ) {
    }
}

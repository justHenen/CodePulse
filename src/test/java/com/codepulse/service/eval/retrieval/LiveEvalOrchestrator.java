package com.codepulse.service.eval.retrieval;

import com.codepulse.entity.CodeSymbol;
import com.codepulse.service.parser.GenericCodeSplitter;
import com.codepulse.service.parser.JavaAstCodeParser;
import com.codepulse.service.parser.ParsedCodeChunk;
import com.codepulse.service.vector.CodeVectorPoint;
import com.codepulse.service.vector.EmbeddingService;
import com.codepulse.service.vector.QdrantVectorService;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 1C 真实 RAG 检索消融编排器（建索引 + 五组独立计时查询 + 断点续跑 + 脱敏日志 + 真实报告输出）。
 * <p>
 * 关键特性：
 * <ul>
 *     <li>仅按筛选子集涉及的仓库与切片策略构建索引，支持单仓少量题冒烟或全量 3 仓 6 索引 × 60 题 × 5 组 = 300 条；</li>
 *     <li>16 条/批有限并发向量化 + 限速退避 + {@link LiveEvalVectorCache} 内容指纹断点缓存，避免中途失败重复调用；</li>
 *     <li>AST 索引写入 MySQL {@code cp_code_symbol} 与 Qdrant {@code cp_eval_1c} 使用完全一致的逻辑 {@code repoId} 与确定性 {@code pointId}，
 *         确保 D/E 组 {@code RrfFusion} 准确合并双路命中；通用行窗（A 组）在 Qdrant 同集合使用独立 {@code repoId + 100000} 物理隔离；</li>
 *     <li>关闭 Redis 缓存、不跨组缓存查询向量，每组独立测延迟，并按单题检查点支持失败恢复与断点续跑。</li>
 * </ul>
 */
public final class LiveEvalOrchestrator {

    /**
     * 1C 真实评测报告模式标识（与离线模拟报告 {@code OFFLINE_SIMULATED_ADAPTER_FULL_RUN} 严格区分）。
     */
    public static final String EXECUTION_MODE_REAL_LIVE_1C = "REAL_LIVE_EVAL_1C";

    private final RetrievalLiveEvalConfig config;
    private final JavaAstCodeParser javaAstCodeParser;
    private final GenericCodeSplitter genericCodeSplitter;
    private final EmbeddingService embeddingService;
    private final QdrantVectorService qdrantVectorService;
    private final LiveEvalStorageAdapter.SymbolRepository symbolRepository;
    private final RetrievalAblationPorts.VectorSearchPort vectorSearchPort;
    private final RetrievalAblationPorts.KeywordSearchPort keywordSearchPort;
    private final RetrievalAblationPorts.RerankPort rerankPort;
    private final LiveEvalVectorCache vectorCache;
    private final LiveEvalQueryCheckpointStore checkpointStore;
    private final ObjectMapper objectMapper;
    private final Function<RetrievalEvalDataset.RepoTarget, List<GitTreeSourceLoader.LoadedSourceFile>> sourceLoader;

    /**
     * 构造 1C 编排器（全部依赖通过构造器注入）。
     */
    public LiveEvalOrchestrator(
            RetrievalLiveEvalConfig config,
            JavaAstCodeParser javaAstCodeParser,
            GenericCodeSplitter genericCodeSplitter,
            EmbeddingService embeddingService,
            QdrantVectorService qdrantVectorService,
            LiveEvalStorageAdapter.SymbolRepository symbolRepository,
            RetrievalAblationPorts.VectorSearchPort vectorSearchPort,
            RetrievalAblationPorts.KeywordSearchPort keywordSearchPort,
            RetrievalAblationPorts.RerankPort rerankPort,
            LiveEvalVectorCache vectorCache,
            LiveEvalQueryCheckpointStore checkpointStore,
            ObjectMapper objectMapper,
            Function<RetrievalEvalDataset.RepoTarget, List<GitTreeSourceLoader.LoadedSourceFile>> sourceLoader) {
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.javaAstCodeParser = Objects.requireNonNull(javaAstCodeParser, "javaAstCodeParser 不能为空");
        this.genericCodeSplitter = Objects.requireNonNull(genericCodeSplitter, "genericCodeSplitter 不能为空");
        this.embeddingService = Objects.requireNonNull(embeddingService, "embeddingService 不能为空");
        this.qdrantVectorService = Objects.requireNonNull(qdrantVectorService, "qdrantVectorService 不能为空");
        this.symbolRepository = Objects.requireNonNull(symbolRepository, "symbolRepository 不能为空");
        this.vectorSearchPort = Objects.requireNonNull(vectorSearchPort, "vectorSearchPort 不能为空");
        this.keywordSearchPort = Objects.requireNonNull(keywordSearchPort, "keywordSearchPort 不能为空");
        this.rerankPort = Objects.requireNonNull(rerankPort, "rerankPort 不能为空");
        this.vectorCache = Objects.requireNonNull(vectorCache, "vectorCache 不能为空");
        this.checkpointStore = Objects.requireNonNull(checkpointStore, "checkpointStore 不能为空");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
        this.sourceLoader = Objects.requireNonNull(sourceLoader, "sourceLoader 不能为空");
    }

    /**
     * 执行完整 1C 真实评测流程：按需建索引 -> 五组独立计时查询 -> 严格计数校验 -> 输出 JSON / Markdown 报告。
     *
     * @param dataset   冻结的 60 题评测集
     * @param selection 经严格校验的仓库/题目/组筛选条件
     * @return 1C 完整执行汇总（含索引构建统计、指标与输出文件路径）
     */
    public LiveEvalOutcome execute(RetrievalEvalDataset.DatasetDocument dataset,
                                   RetrievalAblationRunner.RunSelection selection) throws IOException {
        Objects.requireNonNull(dataset, "dataset 不能为空");
        Objects.requireNonNull(selection, "selection 不能为空");

        RetrievalAblationRunner.AblationHyperParams hyperParams = RetrievalAblationRunner.AblationHyperParams.standard();
        Map<String, RetrievalEvalDataset.RepoTarget> repoMap = RetrievalEvalDataset.indexRepositories(dataset);

        List<RetrievalEvalDataset.EvalQuestion> selectedQuestions = dataset.questions().stream()
                .filter(q -> selection.repoKeys().isEmpty() || selection.repoKeys().contains(q.repoKey()))
                .filter(q -> selection.questionIds().isEmpty() || selection.questionIds().contains(q.id()))
                .toList();
        List<RetrievalAblationGroup> selectedGroups = selection.groups().isEmpty()
                ? List.of(RetrievalAblationGroup.values())
                : selection.groups();

        if (selectedQuestions.isEmpty()) {
            throw new IllegalArgumentException("筛选后无匹配评测题目，拒绝静默通过");
        }

        Set<String> neededRepoKeys = selectedQuestions.stream()
                .map(RetrievalEvalDataset.EvalQuestion::repoKey)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        boolean needsGenericVector = selectedGroups.stream()
                .anyMatch(g -> g.chunkingStrategy() == RetrievalAblationGroup.ChunkingStrategy.GENERIC_LINE_80_15);
        boolean needsAstVector = selectedGroups.stream()
                .anyMatch(g -> g.usesVector() && g.chunkingStrategy() == RetrievalAblationGroup.ChunkingStrategy.JAVA_AST);
        boolean needsAstKeyword = selectedGroups.stream()
                .anyMatch(RetrievalAblationGroup::usesKeyword);

        System.out.printf("[1C-START] repos=%d questions=%d groups=%d totalRuns=%d embedModel=%s rerankModel=%s collection=%s%n",
                neededRepoKeys.size(), selectedQuestions.size(), selectedGroups.size(),
                selectedQuestions.size() * selectedGroups.size(),
                config.embeddingModel(), config.rerankModel(), config.qdrantCollection());

        // 1. 构建所需真实索引（Qdrant 同集合独立 repoId 隔离 + MySQL cp_code_symbol AST 符号表）
        List<IndexBuildSummary> indexSummaries = new ArrayList<>();
        for (String repoKey : neededRepoKeys) {
            RetrievalEvalDataset.RepoTarget repo = repoMap.get(repoKey);
            if (repo == null) {
                throw new IllegalStateException("未注册仓库元数据: " + repoKey);
            }
            List<GitTreeSourceLoader.LoadedSourceFile> files = sourceLoader.apply(repo);
            if (files == null || files.isEmpty()) {
                throw new IllegalStateException("未加载到主源码 Java 文件: repo=" + repoKey);
            }

            if (needsGenericVector) {
                List<ParsedCodeChunk> genericChunks = splitGeneric(files);
                indexSummaries.add(buildVectorIndex(
                        repo, RetrievalAblationGroup.ChunkingStrategy.GENERIC_LINE_80_15, genericChunks, false));
            }
            if (needsAstVector || needsAstKeyword) {
                List<ParsedCodeChunk> astChunks = parseAstWithFallback(files);
                if (needsAstVector) {
                    indexSummaries.add(buildVectorIndex(
                            repo, RetrievalAblationGroup.ChunkingStrategy.JAVA_AST, astChunks, needsAstKeyword));
                } else {
                    indexSummaries.add(buildMysqlOnlyAstIndex(repo, astChunks));
                }
            }
        }

        // 2. 五组独立计时查询（禁用 Redis 缓存、不跨组缓存查询向量，单题落盘检查点支持断点续跑）
        RetrievalAblationRunner runner = new RetrievalAblationRunner(
                vectorSearchPort, keywordSearchPort, rerankPort, hyperParams);
        Map<RetrievalAblationGroup, List<RetrievalAblationRunner.QueryGroupRun>> runsByGroup = new LinkedHashMap<>();
        int checkpointHits = 0;
        int liveExecuted = 0;

        for (RetrievalAblationGroup group : selectedGroups) {
            List<RetrievalAblationRunner.QueryGroupRun> groupRuns = new ArrayList<>(selectedQuestions.size());
            for (int idx = 0; idx < selectedQuestions.size(); idx++) {
                RetrievalEvalDataset.EvalQuestion question = selectedQuestions.get(idx);
                RetrievalEvalDataset.RepoTarget repo = repoMap.get(question.repoKey());

                Optional<RetrievalAblationRunner.QueryGroupRun> cachedRun = Optional.empty();
                if (config.resumeEnabled() && !config.forceRerunQueries()) {
                    cachedRun = checkpointStore.loadResumable(
                            group, question, repo.repoId(), config.embeddingModel(), config.rerankModel(), hyperParams);
                }

                RetrievalAblationRunner.QueryGroupRun run;
                boolean resumed;
                if (cachedRun.isPresent()) {
                    run = cachedRun.get();
                    resumed = true;
                    checkpointHits++;
                } else {
                    RetrievalAblationRunner.QueryGroupRun rawRun = runner.executeSingle(group, repo, question);
                    String cleanError = config.sanitizeMessage(rawRun.failureReason());
                    run = withSanitizedError(rawRun, cleanError);
                    checkpointStore.save(run, config.embeddingModel(), config.rerankModel(), hyperParams, cleanError);
                    resumed = false;
                    liveExecuted++;
                }
                groupRuns.add(run);

                System.out.printf("[1C-QUERY] group=%s progress=%d/%d q=%s resumed=%s totalMs=%d final=%d failed=%s degraded=%s%n",
                        group.shortCode(), idx + 1, selectedQuestions.size(), question.id(),
                        resumed, run.timingsMs().totalMs(), run.finalCandidates().size(), run.failed(), run.degraded());
            }
            runsByGroup.put(group, List.copyOf(groupRuns));
        }

        // 3. 指标汇总与严格数量校验（失败与降级完整保留并计入分母，绝不静默丢弃）
        RetrievalAblationRunner.AblationExecutionResult execution = new RetrievalAblationRunner.AblationExecutionResult(
                hyperParams, selectedQuestions, selectedGroups, runsByGroup);
        Map<RetrievalAblationGroup, RetrievalEvalMetrics.GroupMetricsReport> metricsByGroup =
                RetrievalEvalMetrics.evaluateAll(execution);

        int expectedRunCount = selectedQuestions.size() * selectedGroups.size();
        int actualRunCount = runsByGroup.values().stream().mapToInt(List::size).sum();
        if (actualRunCount != expectedRunCount) {
            throw new IllegalStateException("1C 轨迹数量校验失败: expected=" + expectedRunCount + ", actual=" + actualRunCount);
        }
        int totalFailed = 0;
        int totalDegraded = 0;
        for (RetrievalAblationGroup group : selectedGroups) {
            RetrievalEvalMetrics.GroupMetricsReport gm = metricsByGroup.get(group);
            if (gm == null || gm.overall().totalQueries() != selectedQuestions.size()) {
                throw new IllegalStateException("1C 实验组指标条目数不匹配: group=" + group.shortCode());
            }
            totalFailed += gm.overall().failedQueries();
            totalDegraded += gm.overall().degradedQueries();
        }

        // 4. 输出明确区分真实 1C 与离线模拟的 JSON / Markdown 报告
        String disclaimer = buildLiveDisclaimer(indexSummaries, checkpointHits, liveExecuted, totalFailed, totalDegraded);
        RetrievalAblationReportWriter.WrittenReportPaths reportPaths = RetrievalAblationReportWriter.writeAblationReport(
                config.outputDir(),
                "live-eval",
                EXECUTION_MODE_REAL_LIVE_1C,
                disclaimer,
                execution,
                metricsByGroup,
                objectMapper
        );

        System.out.printf("[1C-DONE] totalRuns=%d liveExecuted=%d checkpointResumed=%d failed=%d degraded=%d report=%s%n",
                actualRunCount, liveExecuted, checkpointHits, totalFailed, totalDegraded, reportPaths.latestMarkdown());

        return new LiveEvalOutcome(
                EXECUTION_MODE_REAL_LIVE_1C,
                indexSummaries,
                execution,
                metricsByGroup,
                actualRunCount,
                liveExecuted,
                checkpointHits,
                totalFailed,
                totalDegraded,
                reportPaths
        );
    }

    private IndexBuildSummary buildVectorIndex(RetrievalEvalDataset.RepoTarget repo,
                                               RetrievalAblationGroup.ChunkingStrategy strategy,
                                               List<ParsedCodeChunk> chunks,
                                               boolean syncMysqlSymbols) throws IOException {
        long storageRepoId = RetrievalLiveEvalConfig.storageRepoIdFor(repo.repoId(), strategy);
        String scopeKey = LiveEvalVectorCache.scopeKey(storageRepoId, strategy, repo.commitSha());
        int batchSize = RealRepoDryRunExecutor.EMBEDDING_BATCH_SIZE;
        int totalBatches = RealRepoDryRunExecutor.computeBatches(chunks.size(), batchSize);

        List<String> embeddingTexts = new ArrayList<>(chunks.size());
        for (ParsedCodeChunk chunk : chunks) {
            embeddingTexts.add(chunk.buildEmbeddingText(RealRepoDryRunExecutor.EMBEDDING_MAX_CHARS));
        }

        @SuppressWarnings("unchecked")
        List<float[]>[] batchResults = new List[totalBatches];
        AtomicInteger cacheHits = new AtomicInteger(0);
        AtomicInteger apiCalls = new AtomicInteger(0);
        AtomicInteger completedBatches = new AtomicInteger(0);

        ExecutorService pool = Executors.newFixedThreadPool(config.embedConcurrency());
        try {
            List<CompletableFuture<Void>> futures = new ArrayList<>(totalBatches);
            for (int b = 0; b < totalBatches; b++) {
                final int batchIdx = b;
                int start = batchIdx * batchSize;
                int end = Math.min(chunks.size(), start + batchSize);
                List<String> batchTexts = List.copyOf(embeddingTexts.subList(start, end));
                String fingerprint = LiveEvalVectorCache.computeBatchFingerprint(config.embeddingModel(), batchTexts);

                futures.add(CompletableFuture.runAsync(() -> {
                    Optional<List<float[]>> cached = vectorCache.loadBatch(
                            scopeKey, batchIdx, config.embeddingModel(), fingerprint, batchTexts.size());
                    List<float[]> vectors;
                    if (cached.isPresent()) {
                        vectors = cached.get();
                        cacheHits.incrementAndGet();
                    } else {
                        vectors = LiveEvalStorageAdapter.executeWithRateLimitBackoff(
                                "embedBatch(" + repo.repoKey() + "/" + strategy.code() + "#" + batchIdx + ")",
                                config.embedMaxRetries(),
                                config.embedBaseBackoffMs(),
                                config,
                                () -> embeddingService.embedTexts(batchTexts, null)
                        );
                        try {
                            vectorCache.saveBatch(scopeKey, batchIdx, config.embeddingModel(), fingerprint, vectors);
                        } catch (IOException ex) {
                            throw new IllegalStateException("写入向量批次缓存失败: " + ex.getMessage(), ex);
                        }
                        apiCalls.incrementAndGet();
                    }
                    batchResults[batchIdx] = vectors;
                    int done = completedBatches.incrementAndGet();
                    if (done == totalBatches || done % 10 == 0) {
                        System.out.printf("[1C-INDEX] repo=%s strategy=%s storageRepoId=%d batch=%d/%d cacheHit=%d apiBatch=%d%n",
                                repo.repoKey(), strategy.code(), storageRepoId, done, totalBatches, cacheHits.get(), apiCalls.get());
                    }
                }, pool));
            }
            try {
                CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
            } catch (CompletionException ex) {
                Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                throw new IllegalStateException(
                        "批量向量化失败: " + config.sanitizeMessage(cause.getMessage()));
            }
        } finally {
            pool.shutdownNow();
        }

        List<CodeVectorPoint> vectorPoints = new ArrayList<>(chunks.size());
        List<CodeSymbol> symbols = syncMysqlSymbols ? new ArrayList<>(chunks.size()) : List.of();
        int vectorDim = 0;

        for (int b = 0; b < totalBatches; b++) {
            int start = b * batchSize;
            List<float[]> vectors = batchResults[b];
            for (int offset = 0; offset < vectors.size(); offset++) {
                int ordinal = start + offset;
                ParsedCodeChunk chunk = chunks.get(ordinal);
                float[] vec = vectors.get(offset);
                if (vectorDim == 0) {
                    vectorDim = vec.length;
                }
                String pointId = RetrievalAblationPorts.deterministicPointId(storageRepoId, repo.commitSha(), chunk, ordinal);
                vectorPoints.add(new CodeVectorPoint(
                        pointId,
                        vec,
                        storageRepoId,
                        repo.repoKey(),
                        repo.commitSha(),
                        chunk.filePath(),
                        chunk.language(),
                        chunk.symbolType().name(),
                        chunk.symbolName(),
                        chunk.qualifiedName(),
                        chunk.signature(),
                        chunk.annotations(),
                        chunk.calledSymbols(),
                        chunk.startLine(),
                        chunk.endLine(),
                        chunk.content()
                ));
                if (syncMysqlSymbols) {
                    symbols.add(toCodeSymbol(pointId, repo.repoId(), repo.commitSha(), chunk));
                }
            }
        }

        if (config.forceRebuildIndex()) {
            LiveEvalStorageAdapter.executeWithRateLimitBackoff(
                    "qdrantDeleteScoped(" + storageRepoId + ")",
                    config.queryMaxRetries(),
                    Math.min(1000L, config.embedBaseBackoffMs()),
                    config,
                    () -> {
                        qdrantVectorService.deleteByRepoAndCommit(storageRepoId, repo.commitSha());
                        return null;
                    }
            );
        }

        LiveEvalStorageAdapter.executeWithRateLimitBackoff(
                "qdrantUpsert(" + repo.repoKey() + "/" + strategy.code() + ")",
                config.queryMaxRetries(),
                Math.min(1000L, config.embedBaseBackoffMs()),
                config,
                () -> {
                    qdrantVectorService.upsertPoints(vectorPoints);
                    return null;
                }
        );

        int mysqlWritten = 0;
        if (syncMysqlSymbols) {
            mysqlWritten = symbolRepository.syncRepoCommitSymbols(
                    repo.repoId(), repo.commitSha(), symbols, config.forceRebuildIndex());
        }

        System.out.printf("[1C-INDEX-DONE] repo=%s strategy=%s storageRepoId=%d chunks=%d dim=%d batches=%d(cache=%d,api=%d) mysqlWritten=%d%n",
                repo.repoKey(), strategy.code(), storageRepoId, chunks.size(), vectorDim,
                totalBatches, cacheHits.get(), apiCalls.get(), mysqlWritten);

        return new IndexBuildSummary(
                repo.repoKey(),
                repo.repoId(),
                storageRepoId,
                repo.commitSha(),
                strategy,
                chunks.size(),
                vectorDim,
                totalBatches,
                cacheHits.get(),
                apiCalls.get(),
                mysqlWritten
        );
    }

    private IndexBuildSummary buildMysqlOnlyAstIndex(RetrievalEvalDataset.RepoTarget repo,
                                                     List<ParsedCodeChunk> astChunks) {
        List<CodeSymbol> symbols = new ArrayList<>(astChunks.size());
        for (int i = 0; i < astChunks.size(); i++) {
            ParsedCodeChunk chunk = astChunks.get(i);
            String pointId = RetrievalAblationPorts.deterministicPointId(repo.repoId(), repo.commitSha(), chunk, i);
            symbols.add(toCodeSymbol(pointId, repo.repoId(), repo.commitSha(), chunk));
        }
        int mysqlWritten = symbolRepository.syncRepoCommitSymbols(
                repo.repoId(), repo.commitSha(), symbols, config.forceRebuildIndex());
        return new IndexBuildSummary(
                repo.repoKey(),
                repo.repoId(),
                repo.repoId(),
                repo.commitSha(),
                RetrievalAblationGroup.ChunkingStrategy.JAVA_AST,
                astChunks.size(),
                0,
                0,
                0,
                0,
                mysqlWritten
        );
    }

    private List<ParsedCodeChunk> splitGeneric(List<GitTreeSourceLoader.LoadedSourceFile> files) {
        List<ParsedCodeChunk> chunks = new ArrayList<>();
        for (GitTreeSourceLoader.LoadedSourceFile file : files) {
            chunks.addAll(genericCodeSplitter.split(file.filePath(), "java", file.content()));
        }
        return chunks;
    }

    private List<ParsedCodeChunk> parseAstWithFallback(List<GitTreeSourceLoader.LoadedSourceFile> files) {
        List<ParsedCodeChunk> chunks = new ArrayList<>();
        for (GitTreeSourceLoader.LoadedSourceFile file : files) {
            List<ParsedCodeChunk> fileChunks = javaAstCodeParser.parse(file.filePath(), file.content())
                    .orElseGet(() -> genericCodeSplitter.split(file.filePath(), "java", file.content()));
            chunks.addAll(fileChunks);
        }
        return chunks;
    }

    private CodeSymbol toCodeSymbol(String pointId, long logicalRepoId, String commitSha, ParsedCodeChunk chunk) {
        return CodeSymbol.builder()
                .pointId(pointId)
                .repoId(logicalRepoId)
                .commitSha(commitSha)
                .filePath(chunk.filePath())
                .language(chunk.language())
                .symbolType(chunk.symbolType().name())
                .symbolName(truncate(chunk.symbolName(), 256))
                .qualifiedName(truncate(chunk.qualifiedName(), 512))
                .signature(truncate(chunk.signature(), 1024))
                .annotations(truncate(writeJsonList(chunk.annotations()), 1024))
                .calledSymbols(writeJsonList(chunk.calledSymbols()))
                .startLine(chunk.startLine())
                .endLine(chunk.endLine())
                .content(chunk.content())
                .contentHash(sha256Hex(chunk.content()))
                .build();
    }

    private String buildLiveDisclaimer(List<IndexBuildSummary> indexSummaries,
                                       int checkpointHits,
                                       int liveExecuted,
                                       int totalFailed,
                                       int totalDegraded) {
        int totalCacheBatches = indexSummaries.stream().mapToInt(IndexBuildSummary::cacheHitBatches).sum();
        int totalApiBatches = indexSummaries.stream().mapToInt(IndexBuildSummary::apiEmbeddedBatches).sum();
        return "【1C 真实评测报告】本报告在隔离 MySQL(cp_eval_1c) 与 Qdrant(cp_eval_1c) 上调用硅基流动真实免费模型 "
                + config.embeddingModel() + " 与 " + config.rerankModel()
                + " 产出（严格区分于离线模拟报告）；关闭 Redis 缓存、不跨组缓存查询向量、按组独立计延迟。"
                + "索引批次统计：缓存命中=" + totalCacheBatches + " 批，实调 API=" + totalApiBatches + " 批；"
                + "查询轨迹统计：实时执行=" + liveExecuted + " 条，检查点续跑=" + checkpointHits
                + " 条，失败(已计入分母)=" + totalFailed + " 条，降级=" + totalDegraded + " 条。"
                + "E 组复用生产 Embedding/Qdrant/KeywordSymbolRetriever/RrfFusion(k=60)/Rerank 算法与平滑降级逻辑，"
                + "与生产 HybridRetrievalService 差异为：关闭 Redis、串行分别计时双路召回、固定 finalTopK=5、限定 language=java 且不做问答层低分拒答。";
    }

    private RetrievalAblationRunner.QueryGroupRun withSanitizedError(RetrievalAblationRunner.QueryGroupRun run,
                                                                     String sanitizedError) {
        return new RetrievalAblationRunner.QueryGroupRun(
                run.group(),
                run.questionId(),
                run.repoKey(),
                run.repoId(),
                run.commitSha(),
                run.category(),
                run.questionText(),
                run.vectorCandidates(),
                run.keywordCandidates(),
                run.rrfCandidates(),
                run.rerankCandidates(),
                run.finalCandidates(),
                run.timingsMs(),
                run.failed(),
                run.degraded(),
                run.vectorFailed(),
                run.keywordFailed(),
                run.rerankDegraded(),
                sanitizedError,
                run.crossScopeFilteredCount()
        );
    }

    private String writeJsonList(List<String> list) {
        if (list == null || list.isEmpty()) {
            return "[]";
        }
        try {
            return objectMapper.writeValueAsString(list);
        } catch (Exception ex) {
            return "[]";
        }
    }

    private static String sha256Hex(String content) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((content == null ? "" : content).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JVM 缺少 SHA-256 算法", ex);
        }
    }

    private static String truncate(String raw, int maxLen) {
        if (raw == null) {
            return "";
        }
        return raw.length() <= maxLen ? raw : raw.substring(0, maxLen);
    }

    /**
     * 单套真实索引构建统计摘要。
     */
    public record IndexBuildSummary(
            String repoKey,
            long logicalRepoId,
            long storageRepoId,
            String commitSha,
            RetrievalAblationGroup.ChunkingStrategy strategy,
            int chunkCount,
            int vectorDimension,
            int totalBatches,
            int cacheHitBatches,
            int apiEmbeddedBatches,
            int mysqlRowsWritten
    ) {
    }

    /**
     * 一次 1C 真实评测运行的完整结果汇总。
     */
    public record LiveEvalOutcome(
            String executionMode,
            List<IndexBuildSummary> indexSummaries,
            RetrievalAblationRunner.AblationExecutionResult execution,
            Map<RetrievalAblationGroup, RetrievalEvalMetrics.GroupMetricsReport> metricsByGroup,
            int totalRunCount,
            int liveExecutedCount,
            int checkpointResumedCount,
            int totalFailedCount,
            int totalDegradedCount,
            RetrievalAblationReportWriter.WrittenReportPaths reportPaths
    ) {
    }
}

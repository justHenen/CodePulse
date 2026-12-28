package com.codepulse.service.retrieval;

import com.codepulse.config.AiProperties;
import com.codepulse.exception.BusinessException;
import com.codepulse.service.security.RedisMutexLock;
import com.codepulse.service.vector.EmbeddingService;
import com.codepulse.service.vector.QdrantSearchHit;
import com.codepulse.service.vector.QdrantVectorService;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 混合检索编排服务：双路并发召回（Qdrant 语义向量 + 精确符号/BM25 关键词）→ RRF 融合 → 硅基流动 Rerank 精排。
 * <p>
 * 全程在数据库事务外执行，且所有底层召回强制绑定 {@code repoId + commitSha} 双键物理隔离。
 * 关键词召回子任务投递至与 {@code qaStreamExecutor} 物理隔离的 {@code retrievalKeywordExecutor}，
 * 并通过有界超时与拒绝策略降级防止线程饥饿死锁或慢查询拖死在线问答线程。
 */
@Slf4j
@Service
public class HybridRetrievalService {

    /**
     * 关键词召回子任务默认有界等待超时（毫秒），超时后取消子任务并降级为仅向量路召回（不写缓存）。
     */
    static final long DEFAULT_KEYWORD_RECALL_TIMEOUT_MS = 5_000L;

    private final EmbeddingService embeddingService;
    private final QdrantVectorService qdrantVectorService;
    private final KeywordSymbolRetriever keywordSymbolRetriever;
    private final SiliconFlowRerankService rerankService;
    private final AiProperties aiProperties;
    private final Executor keywordRecallExecutor;
    private final RetrievalCacheService retrievalCacheService;
    private final long keywordRecallTimeoutMs;

    /**
     * 构造混合检索编排服务（Spring 主构造器，启用 Redis 检索结果缓存与独立关键词召回线程池）。
     */
    @Autowired
    public HybridRetrievalService(EmbeddingService embeddingService,
                                  QdrantVectorService qdrantVectorService,
                                  KeywordSymbolRetriever keywordSymbolRetriever,
                                  SiliconFlowRerankService rerankService,
                                  AiProperties aiProperties,
                                  @Qualifier("retrievalKeywordExecutor") Executor keywordRecallExecutor,
                                  RetrievalCacheService retrievalCacheService) {
        this(embeddingService, qdrantVectorService, keywordSymbolRetriever, rerankService,
                aiProperties, keywordRecallExecutor, retrievalCacheService, DEFAULT_KEYWORD_RECALL_TIMEOUT_MS);
    }

    /**
     * 兼容构造器（不启用缓存，便于仅测试底层双路召回与 Rerank 的单元测试调用）。
     */
    public HybridRetrievalService(EmbeddingService embeddingService,
                                  QdrantVectorService qdrantVectorService,
                                  KeywordSymbolRetriever keywordSymbolRetriever,
                                  SiliconFlowRerankService rerankService,
                                  AiProperties aiProperties,
                                  Executor keywordRecallExecutor) {
        this(embeddingService, qdrantVectorService, keywordSymbolRetriever, rerankService,
                aiProperties, keywordRecallExecutor, null, DEFAULT_KEYWORD_RECALL_TIMEOUT_MS);
    }

    /**
     * 包级可见构造器（允许单元测试注入短超时阈值，快速验证超时降级与不写缓存语义）。
     */
    HybridRetrievalService(EmbeddingService embeddingService,
                           QdrantVectorService qdrantVectorService,
                           KeywordSymbolRetriever keywordSymbolRetriever,
                           SiliconFlowRerankService rerankService,
                           AiProperties aiProperties,
                           Executor keywordRecallExecutor,
                           RetrievalCacheService retrievalCacheService,
                           long keywordRecallTimeoutMs) {
        this.embeddingService = embeddingService;
        this.qdrantVectorService = qdrantVectorService;
        this.keywordSymbolRetriever = keywordSymbolRetriever;
        this.rerankService = rerankService;
        this.aiProperties = aiProperties;
        this.keywordRecallExecutor = keywordRecallExecutor;
        this.retrievalCacheService = retrievalCacheService;
        this.keywordRecallTimeoutMs = Math.max(1L, keywordRecallTimeoutMs);
    }

    /**
     * 在指定仓库与 Commit 物理隔离作用域下执行混合检索与 Rerank 精排。
     *
     * @param repoId         仓库主键 ID（必填）
     * @param commitSha      目标 Commit SHA（必填）
     * @param query          自然语言或代码符号提问
     * @param languageFilter 可选语言过滤
     * @param requestedTopK  可选最终返回条数上限（留空或非法时使用配置默认值）
     * @return 混合检索结果（含精排证据、各路命中计数、最高 Rerank 分与总耗时）
     */
    public HybridRetrievalResult retrieve(Long repoId,
                                          String commitSha,
                                          String query,
                                          String languageFilter,
                                          Integer requestedTopK) {
        if (repoId == null || commitSha == null || commitSha.isBlank()) {
            throw new BusinessException(400, "混合检索必须提供有效的 repoId 与 commitSha");
        }
        if (query == null || query.isBlank()) {
            throw new BusinessException(400, "检索问题不能为空");
        }

        long startNanos = System.nanoTime();
        AiProperties.Retrieval cfg = aiProperties.getRetrieval();
        int vectorTopK = Math.max(1, cfg.getVectorTopK());
        int keywordTopK = Math.max(1, cfg.getKeywordTopK());
        int rrfK = Math.max(1, cfg.getRrfK());
        int rerankLimit = Math.max(1, cfg.getRerankCandidateLimit());
        int finalTopK = (requestedTopK != null && requestedTopK >= 1)
                ? Math.min(20, requestedTopK)
                : Math.max(1, cfg.getFinalTopK());
        String normalizedCommit = commitSha.trim();
        String trimmedQuery = query.trim();

        // 未装配缓存服务时直接执行原检索流程
        if (retrievalCacheService == null) {
            return executeRetrieval(repoId, normalizedCommit, trimmedQuery, languageFilter,
                    vectorTopK, keywordTopK, rrfK, rerankLimit, finalTopK, startNanos).result();
        }

        // 查询索引版本号并构造缓存 Key；若 Redis 异常则跳过缓存，直接走原检索流程
        Optional<String> cacheKeyOpt = retrievalCacheService.resolveCacheKey(
                repoId, normalizedCommit, trimmedQuery, languageFilter,
                finalTopK, vectorTopK, keywordTopK, rrfK, rerankLimit);
        if (cacheKeyOpt.isEmpty()) {
            return executeRetrieval(repoId, normalizedCommit, trimmedQuery, languageFilter,
                    vectorTopK, keywordTopK, rrfK, rerankLimit, finalTopK, startNanos).result();
        }

        String cacheKey = cacheKeyOpt.get();

        // 第一次查缓存：命中直接返回（retrievalCostMs 使用本次读缓存耗时，而非缓存中的旧检索耗时）
        Optional<HybridRetrievalResult> firstHit = retrievalCacheService.get(cacheKey);
        if (firstHit.isPresent()) {
            return withCacheHitMetrics(firstHit.get(), repoId, normalizedCommit, startNanos, false);
        }

        // 未命中：防击穿协同加锁（等待期间首线程一旦写入缓存即直接并发返回，消除锁串行护航效应）；拿到锁后二次检查缓存，超时降级直查
        RetrievalCacheService.LockOrCacheResult lockOrCache = retrievalCacheService.acquireLockOrAwaitCache(cacheKey);
        if (lockOrCache != null && lockOrCache.cachedResult() != null) {
            return withCacheHitMetrics(lockOrCache.cachedResult(), repoId, normalizedCommit, startNanos, true);
        }
        RedisMutexLock.LockHandle lockHandle = lockOrCache == null ? null : lockOrCache.lockHandle();
        try {
            if (lockHandle != null) {
                Optional<HybridRetrievalResult> secondHit = retrievalCacheService.get(cacheKey);
                if (secondHit.isPresent()) {
                    return withCacheHitMetrics(secondHit.get(), repoId, normalizedCommit, startNanos, true);
                }
            }

            RetrievalExecution execution = executeRetrieval(
                    repoId, normalizedCommit, trimmedQuery, languageFilter,
                    vectorTopK, keywordTopK, rrfK, rerankLimit, finalTopK, startNanos);
            // 严禁缓存降级结果（向量召回失败、关键词召回失败、Rerank 回退 RRF 时均不写缓存）
            if (!execution.degraded()) {
                retrievalCacheService.put(cacheKey, execution.result());
            } else {
                log.info("混合检索发生降级，跳过写入缓存: repoId={}, commit={}", repoId, shortSha(normalizedCommit));
            }
            return execution.result();
        } finally {
            retrievalCacheService.unlock(lockHandle);
        }
    }

    private RetrievalExecution executeRetrieval(Long repoId,
                                                String normalizedCommit,
                                                String trimmedQuery,
                                                String languageFilter,
                                                int vectorTopK,
                                                int keywordTopK,
                                                int rrfK,
                                                int rerankLimit,
                                                int finalTopK,
                                                long startNanos) {
        // 1. 双路并发召回：路一（Embedding + Qdrant 语义向量）与路二（独立线程池执行精确符号 + BM25 关键词）
        CompletableFuture<List<RetrievedCodeCandidate>> keywordFuture = null;
        boolean keywordRejected = false;
        try {
            keywordFuture = CompletableFuture.supplyAsync(
                    () -> keywordSymbolRetriever.searchScoped(repoId, normalizedCommit, trimmedQuery, keywordTopK, languageFilter),
                    keywordRecallExecutor
            );
        } catch (RejectedExecutionException ex) {
            keywordRejected = true;
            log.warn("关键词召回专用线程池满载触发拒绝策略，降级为仅向量路召回并跳过缓存写入: repoId={}, reason={}",
                    repoId, ex.getMessage());
        }

        List<RetrievedCodeCandidate> vectorCandidates = List.of();
        RuntimeException vectorError = null;
        boolean vectorDegraded = false;
        try {
            vectorCandidates = recallFromVector(repoId, normalizedCommit, trimmedQuery, vectorTopK, languageFilter);
        } catch (BusinessException ex) {
            if (ex.getCode() == 400 || ex.getCode() == 503) {
                cancelFutureQuietly(keywordFuture);
                throw ex;
            }
            vectorError = ex;
            vectorDegraded = true;
            log.warn("语义向量召回路异常，将尝试基于关键词路继续检索: repoId={}, reason={}", repoId, ex.getMessage());
        }

        KeywordRecallOutcome keywordOutcome = awaitKeywordRecall(keywordFuture, keywordRejected, repoId);
        List<RetrievedCodeCandidate> keywordCandidates = keywordOutcome.candidates();
        boolean keywordDegraded = keywordOutcome.degraded();

        if (vectorCandidates.isEmpty() && keywordCandidates.isEmpty() && vectorError != null) {
            throw vectorError;
        }

        // 2. RRF（Reciprocal Rank Fusion）无量纲排名融合
        List<RetrievedCodeCandidate> fused = RrfFusion.fuse(vectorCandidates, keywordCandidates, rrfK, rerankLimit);
        if (fused.isEmpty()) {
            long costMs = elapsedMs(startNanos);
            HybridRetrievalResult emptyResult = new HybridRetrievalResult(
                    List.of(), vectorCandidates.size(), keywordCandidates.size(), 0, 0.0d, costMs);
            return new RetrievalExecution(emptyResult, vectorDegraded || keywordDegraded);
        }

        // 3. 硅基流动 Rerank（BAAI/bge-reranker-v2-m3）精排（瞬态异常时平滑降级为 RRF 融合排序）
        List<RetrievedCodeCandidate> reranked;
        boolean rerankDegraded = false;
        try {
            reranked = rerankService.rerank(trimmedQuery, fused, finalTopK);
        } catch (BusinessException ex) {
            if (ex.getCode() == 400 || ex.getCode() == 503) {
                throw ex;
            }
            rerankDegraded = true;
            log.warn("Rerank 精排服务异常，已平滑降级为 RRF 融合排序结果: repoId={}, reason={}", repoId, ex.getMessage());
            reranked = fused.size() > finalTopK ? new ArrayList<>(fused.subList(0, finalTopK)) : new ArrayList<>(fused);
        }
        double maxRerankScore = reranked.stream()
                .map(RetrievedCodeCandidate::getRerankScore)
                .filter(score -> score != null && !Double.isNaN(score))
                .mapToDouble(Double::doubleValue)
                .max()
                .orElse(0.0d);

        boolean degraded = vectorDegraded || keywordDegraded || rerankDegraded;
        long costMs = elapsedMs(startNanos);
        log.info("混合检索完成: cacheHit=false, degraded={}, repoId={}, commit={}, vectorHits={}, keywordHits={}, fused={}, reranked={}, maxRerankScore={}, cost={}ms",
                degraded, repoId, shortSha(normalizedCommit), vectorCandidates.size(), keywordCandidates.size(),
                fused.size(), reranked.size(), maxRerankScore, costMs);

        HybridRetrievalResult result = new HybridRetrievalResult(
                reranked,
                vectorCandidates.size(),
                keywordCandidates.size(),
                fused.size(),
                maxRerankScore,
                costMs
        );
        return new RetrievalExecution(result, degraded);
    }

    private HybridRetrievalResult withCacheHitMetrics(HybridRetrievalResult cached,
                                                      Long repoId,
                                                      String normalizedCommit,
                                                      long startNanos,
                                                      boolean afterLock) {
        long cacheReadCostMs = elapsedMs(startNanos);
        log.info("混合检索命中缓存: cacheHit=true, afterLock={}, repoId={}, commit={}, candidates={}, maxRerankScore={}, cost={}ms",
                afterLock, repoId, shortSha(normalizedCommit),
                cached.candidates() == null ? 0 : cached.candidates().size(),
                cached.maxRerankScore(), cacheReadCostMs);
        return new HybridRetrievalResult(
                cached.candidates(),
                cached.vectorHitCount(),
                cached.keywordHitCount(),
                cached.fusedCandidateCount(),
                cached.maxRerankScore(),
                cacheReadCostMs,
                true
        );
    }

    private List<RetrievedCodeCandidate> recallFromVector(Long repoId,
                                                          String commitSha,
                                                          String query,
                                                          int vectorTopK,
                                                          String languageFilter) {
        float[] queryVector = embeddingService.embedQuery(query);
        List<QdrantSearchHit> hits = qdrantVectorService.searchScoped(repoId, commitSha, queryVector, vectorTopK, languageFilter);
        if (hits.isEmpty()) {
            return List.of();
        }
        List<RetrievedCodeCandidate> result = new ArrayList<>(hits.size());
        for (int i = 0; i < hits.size(); i++) {
            QdrantSearchHit hit = hits.get(i);
            Set<String> sources = new LinkedHashSet<>();
            sources.add("VECTOR");
            result.add(RetrievedCodeCandidate.builder()
                    .pointId(hit.pointId())
                    .repoId(hit.repoId())
                    .commitSha(hit.commitSha())
                    .filePath(hit.filePath())
                    .language(hit.language())
                    .symbolType(hit.symbolType())
                    .symbolName(hit.symbolName())
                    .qualifiedName(hit.qualifiedName())
                    .signature(hit.signature())
                    .annotations(hit.annotations())
                    .calledSymbols(hit.calledSymbols())
                    .startLine(hit.startLine())
                    .endLine(hit.endLine())
                    .content(hit.content())
                    .vectorScore(Math.round(hit.score() * 10000.0d) / 10000.0d)
                    .vectorRank(i + 1)
                    .recallSources(sources)
                    .build());
        }
        return result;
    }

    private KeywordRecallOutcome awaitKeywordRecall(CompletableFuture<List<RetrievedCodeCandidate>> future,
                                                    boolean rejected,
                                                    Long repoId) {
        if (rejected || future == null) {
            return new KeywordRecallOutcome(List.of(), true);
        }
        try {
            List<RetrievedCodeCandidate> res = future.get(keywordRecallTimeoutMs, TimeUnit.MILLISECONDS);
            return new KeywordRecallOutcome(res == null ? List.of() : res, false);
        } catch (TimeoutException ex) {
            future.cancel(true);
            log.warn("精确符号/BM25 关键词召回路超时（>{}ms），已取消子任务并降级为空列表: repoId={}",
                    keywordRecallTimeoutMs, repoId);
            return new KeywordRecallOutcome(List.of(), true);
        } catch (InterruptedException ex) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            log.warn("等待精确符号/BM25 关键词召回路结果被中断，已取消子任务并降级为空列表: repoId={}", repoId);
            return new KeywordRecallOutcome(List.of(), true);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof BusinessException bex) {
                throw bex;
            }
            log.warn("精确符号/BM25 关键词召回路执行异常，降级为空列表: repoId={}, reason={}",
                    repoId, cause != null ? cause.getMessage() : ex.getMessage());
            return new KeywordRecallOutcome(List.of(), true);
        }
    }

    private void cancelFutureQuietly(CompletableFuture<?> future) {
        if (future != null && !future.isDone()) {
            future.cancel(true);
        }
    }

    private record KeywordRecallOutcome(List<RetrievedCodeCandidate> candidates, boolean degraded) {
    }

    private record RetrievalExecution(HybridRetrievalResult result, boolean degraded) {
    }

    private long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private String shortSha(String sha) {
        return sha.length() <= 8 ? sha : sha.substring(0, 8);
    }

    /**
     * 混合检索汇总结果。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record HybridRetrievalResult(
            List<RetrievedCodeCandidate> candidates,
            int vectorHitCount,
            int keywordHitCount,
            int fusedCandidateCount,
            double maxRerankScore,
            long retrievalCostMs,
            boolean cacheHit
    ) {
        /**
         * 默认未命中缓存的便捷构造器（兼容旧测试与回源检索路径）。
         */
        public HybridRetrievalResult(List<RetrievedCodeCandidate> candidates,
                                     int vectorHitCount,
                                     int keywordHitCount,
                                     int fusedCandidateCount,
                                     double maxRerankScore,
                                     long retrievalCostMs) {
            this(candidates, vectorHitCount, keywordHitCount, fusedCandidateCount, maxRerankScore, retrievalCostMs, false);
        }
    }
}

package com.codepulse.integration;

import com.codepulse.config.AiProperties;
import com.codepulse.service.retrieval.HybridRetrievalService;
import com.codepulse.service.retrieval.KeywordSymbolRetriever;
import com.codepulse.service.retrieval.RetrievalCacheService;
import com.codepulse.service.retrieval.RetrievedCodeCandidate;
import com.codepulse.service.retrieval.SiliconFlowRerankService;
import com.codepulse.service.vector.EmbeddingService;
import com.codepulse.service.vector.QdrantSearchHit;
import com.codepulse.service.vector.QdrantVectorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * 真实 Redis 7 混合检索缓存基准与防击穿集成测试。
 * <p>
 * 用于实测并量化以下三组可复现指标（依赖本地 Redis 7 容器运行）：
 * <ol>
 *     <li><b>防击穿并发回源合并</b>：64 线程同时并发请求同一未命中热点 Key，在真实 Redis {@code SET NX PX} 互斥锁 + 双重检查下，
 *         验证仅 1 次穿透到下游回源，其余 63 次走缓存命中；</li>
 *     <li><b>真实 Redis 命中耗时 vs 回源耗时（P50 / P95）</b>：在典型 350ms 外部检索延迟下对比冷查与真实 Redis 7 缓存读耗时；</li>
 *     <li><b>版本号逻辑失效零脏读</b>：调用 {@link RetrievalCacheService#bumpIndexVersion} 后，同 Commit 立刻失效并回源，无需 {@code SCAN}。</li>
 * </ol>
 * <p>
 * 运行方式：{@code mvn test -Dtest=RetrievalCacheBenchmarkIntegrationTest -Dcodepulse.run.it=true}
 */
@SpringBootTest(properties = {
        "codepulse.queue.enabled=false",
        "codepulse.recovery.enabled=false",
        "codepulse.rate-limit.enabled=false"
})
@EnabledIfSystemProperty(named = "codepulse.run.it", matches = "true")
class RetrievalCacheBenchmarkIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(RetrievalCacheBenchmarkIntegrationTest.class);
    private static final long BENCH_REPO_ID = 990001L;

    @Autowired
    private HybridRetrievalService hybridRetrievalService;
    @Autowired
    private RetrievalCacheService retrievalCacheService;
    @Autowired
    private StringRedisTemplate stringRedisTemplate;
    @Autowired
    private AiProperties aiProperties;

    @MockitoBean
    private EmbeddingService embeddingService;
    @MockitoBean
    private QdrantVectorService qdrantVectorService;
    @MockitoBean
    private KeywordSymbolRetriever keywordSymbolRetriever;
    @MockitoBean
    private SiliconFlowRerankService rerankService;

    private final List<String> createdCommitShas = new ArrayList<>();

    @AfterEach
    void cleanRedisKeys() {
        for (String sha : createdCommitShas) {
            Set<String> keys = stringRedisTemplate.keys("codepulse:retrieval:*:" + BENCH_REPO_ID + ":" + sha + "*");
            if (keys != null && !keys.isEmpty()) {
                stringRedisTemplate.delete(keys);
            }
            Set<String> lockKeys = stringRedisTemplate.keys("codepulse:lock:retrieval:" + BENCH_REPO_ID + ":" + sha + "*");
            if (lockKeys != null && !lockKeys.isEmpty()) {
                stringRedisTemplate.delete(lockKeys);
            }
        }
        createdCommitShas.clear();
    }

    @Test
    void shouldCoalesce64ConcurrentHotspotCacheMissesToSingleBackendOriginCallOnRealRedis() throws Exception {
        String commitSha = "bench-stampede-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        createdCommitShas.add(commitSha);

        AtomicInteger backendOriginCalls = new AtomicInteger(0);
        stubTimedBackendRetrieval(BENCH_REPO_ID, commitSha, 180L, 60L, 120L, backendOriginCalls);

        int concurrency = 64;
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(concurrency);

        AtomicInteger cacheHits = new AtomicInteger(0);
        AtomicInteger cacheMisses = new AtomicInteger(0);
        AtomicInteger failures = new AtomicInteger(0);
        List<Long> latencies = Collections.synchronizedList(new ArrayList<>(concurrency));

        try {
            for (int i = 0; i < concurrency; i++) {
                pool.execute(() -> {
                    ready.countDown();
                    try {
                        go.await(5, TimeUnit.SECONDS);
                        long t0 = System.nanoTime();
                        HybridRetrievalService.HybridRetrievalResult res = hybridRetrievalService.retrieve(
                                BENCH_REPO_ID, commitSha, "DistributedLock 如何防脑裂", "java", 6);
                        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
                        latencies.add(elapsedMs);
                        assertThat(res.candidates()).hasSize(1);
                        if (res.cacheHit()) {
                            cacheHits.incrementAndGet();
                        } else {
                            cacheMisses.incrementAndGet();
                        }
                    } catch (Throwable ex) {
                        log.error("并发防击穿测试线程失败", ex);
                        failures.incrementAndGet();
                    } finally {
                        done.countDown();
                    }
                });
            }

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            assertThat(done.await(15, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(failures.get()).isZero();
        assertThat(backendOriginCalls.get()).isEqualTo(1);
        assertThat(cacheMisses.get()).isEqualTo(1);
        assertThat(cacheHits.get()).isEqualTo(concurrency - 1);

        Collections.sort(latencies);
        log.info("[REDIS_BENCH_STAMPEDE] concurrency={}, originCalls={}, cacheHits={}, originReduction={}%, p50={}ms, p95={}ms, max={}ms",
                concurrency, backendOriginCalls.get(), cacheHits.get(),
                String.format("%.1f", (concurrency - backendOriginCalls.get()) * 100.0 / concurrency),
                percentile(latencies, 50), percentile(latencies, 95), latencies.get(latencies.size() - 1));
    }

    @Test
    void shouldMeasureRealRedisCacheLatencyHitRateAndVersionInvalidation() {
        String commitSha = "bench-latency-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        createdCommitShas.add(commitSha);

        AtomicInteger backendOriginCalls = new AtomicInteger(0);
        // 模拟典型外部检索延迟：Embedding+Qdrant 180ms（并行 BM25 50ms）+ Rerank 170ms ≈ 350ms
        stubTimedBackendRetrieval(BENCH_REPO_ID, commitSha, 180L, 50L, 170L, backendOriginCalls);

        // 构造 100 次查询流：包含 25 个唯一高频问题（模拟文档/架构热点问答重复访问，理论命中率 75%）
        int uniqueQuestions = 25;
        int rounds = 4;
        List<Long> missCostsMs = new ArrayList<>();
        List<Long> hitCostsMs = new ArrayList<>();
        List<Long> hitCostsMicros = new ArrayList<>();
        int hitCount = 0;
        int totalRequests = uniqueQuestions * rounds;

        for (int r = 0; r < rounds; r++) {
            for (int q = 0; q < uniqueQuestions; q++) {
                String query = "架构问题 #" + q + " 事务与并发控制实现";
                long t0 = System.nanoTime();
                HybridRetrievalService.HybridRetrievalResult res = hybridRetrievalService.retrieve(
                        BENCH_REPO_ID, commitSha, query, "java", 6);
                long elapsedMicros = (System.nanoTime() - t0) / 1_000L;
                assertThat(res.candidates()).hasSize(1);
                if (res.cacheHit()) {
                    hitCount++;
                    hitCostsMs.add(res.retrievalCostMs());
                    hitCostsMicros.add(elapsedMicros);
                } else {
                    missCostsMs.add(res.retrievalCostMs());
                }
            }
        }

        assertThat(backendOriginCalls.get()).isEqualTo(uniqueQuestions);
        assertThat(hitCount).isEqualTo(totalRequests - uniqueQuestions);

        // 验证同 Commit 版本号逻辑失效（O(1) INCR，无 SCAN）
        long bumpStartNs = System.nanoTime();
        retrievalCacheService.bumpIndexVersion(BENCH_REPO_ID, commitSha);
        long bumpCostMicros = (System.nanoTime() - bumpStartNs) / 1_000L;

        HybridRetrievalService.HybridRetrievalResult afterBump = hybridRetrievalService.retrieve(
                BENCH_REPO_ID, commitSha, "架构问题 #0 事务与并发控制实现", "java", 6);
        assertThat(afterBump.cacheHit()).isFalse();
        assertThat(backendOriginCalls.get()).isEqualTo(uniqueQuestions + 1);

        Collections.sort(missCostsMs);
        Collections.sort(hitCostsMs);
        Collections.sort(hitCostsMicros);

        log.info("[REDIS_BENCH_LATENCY] totalRequests={}, uniqueQueries={}, cacheHits={}, hitRate={}%, missP50={}ms, missP95={}ms, hitP50={}ms ({}us), hitP95={}ms ({}us), versionBump={}us",
                totalRequests, uniqueQuestions, hitCount,
                String.format("%.1f", hitCount * 100.0 / totalRequests),
                percentile(missCostsMs, 50), percentile(missCostsMs, 95),
                percentile(hitCostsMs, 50), percentile(hitCostsMicros, 50),
                percentile(hitCostsMs, 95), percentile(hitCostsMicros, 95),
                bumpCostMicros);
    }

    private void stubTimedBackendRetrieval(Long repoId,
                                           String commitSha,
                                           long vectorSleepMs,
                                           long keywordSleepMs,
                                           long rerankSleepMs,
                                           AtomicInteger originCounter) {
        when(embeddingService.embedQuery(anyString())).thenAnswer(inv -> {
            originCounter.incrementAndGet();
            Thread.sleep(vectorSleepMs);
            return new float[]{0.12f, 0.34f, 0.56f};
        });
        when(qdrantVectorService.searchScoped(eq(repoId), eq(commitSha), any(), anyInt(), any()))
                .thenReturn(List.of(new QdrantSearchHit(
                        "pt-bench-1", 0.89d, repoId, "bench/repo", commitSha,
                        "src/main/java/com/demo/LockService.java", "java", "METHOD", "acquire",
                        "com.demo.LockService#acquire", "public boolean acquire()",
                        List.of("@Override"), List.of("tryLock"), 12, 42, "public boolean acquire() { return true; }"
                )));
        when(keywordSymbolRetriever.searchScoped(eq(repoId), eq(commitSha), anyString(), anyInt(), any()))
                .thenAnswer(inv -> {
                    Thread.sleep(keywordSleepMs);
                    return List.of(RetrievedCodeCandidate.builder()
                            .pointId("pt-bench-1")
                            .repoId(repoId)
                            .commitSha(commitSha)
                            .filePath("src/main/java/com/demo/LockService.java")
                            .language("java")
                            .symbolType("METHOD")
                            .symbolName("acquire")
                            .qualifiedName("com.demo.LockService#acquire")
                            .signature("public boolean acquire()")
                            .annotations(List.of("@Override"))
                            .calledSymbols(List.of("tryLock"))
                            .startLine(12)
                            .endLine(42)
                            .content("public boolean acquire() { return true; }")
                            .keywordScore(9.2d)
                            .keywordRank(1)
                            .recallSources(new LinkedHashSet<>(List.of("KEYWORD")))
                            .build());
                });
        when(rerankService.rerank(anyString(), anyList(), anyInt())).thenAnswer(inv -> {
            Thread.sleep(rerankSleepMs);
            List<RetrievedCodeCandidate> fused = new ArrayList<>(inv.getArgument(1));
            for (RetrievedCodeCandidate c : fused) {
                c.setRerankScore(0.91d);
            }
            return fused;
        });
    }

    private long percentile(List<Long> sortedValues, int p) {
        if (sortedValues.isEmpty()) {
            return 0L;
        }
        int idx = (int) Math.ceil((p / 100.0) * sortedValues.size()) - 1;
        return sortedValues.get(Math.max(0, Math.min(sortedValues.size() - 1, idx)));
    }
}

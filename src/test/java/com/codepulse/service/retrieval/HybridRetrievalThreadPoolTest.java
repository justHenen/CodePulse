package com.codepulse.service.retrieval;

import com.codepulse.config.AiProperties;
import com.codepulse.config.AsyncConfig;
import com.codepulse.config.CodePulseProperties;
import com.codepulse.service.qa.ArchitectureQaService;
import com.codepulse.service.vector.EmbeddingService;
import com.codepulse.service.vector.QdrantSearchHit;
import com.codepulse.service.vector.QdrantVectorService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.lang.reflect.Constructor;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 混合检索并发线程池隔离、防父子共池饥饿死锁、超时降级与拒绝策略降级单元测试。
 */
@ExtendWith(MockitoExtension.class)
class HybridRetrievalThreadPoolTest {

    @Mock
    private EmbeddingService embeddingService;
    @Mock
    private QdrantVectorService qdrantVectorService;
    @Mock
    private KeywordSymbolRetriever keywordSymbolRetriever;
    @Mock
    private SiliconFlowRerankService rerankService;
    @Mock
    private RetrievalCacheService retrievalCacheService;

    private AiProperties aiProperties;

    @BeforeEach
    void setUp() {
        aiProperties = new AiProperties();
    }

    @Test
    void shouldCompleteAll20ConcurrentTasksWithoutStarvationDeadlockWhenPoolsAreIsolated() throws Exception {
        AsyncConfig asyncConfig = new AsyncConfig(new CodePulseProperties());
        ThreadPoolTaskExecutor qaPool = (ThreadPoolTaskExecutor) asyncConfig.qaStreamExecutor();
        ThreadPoolTaskExecutor keywordPool = (ThreadPoolTaskExecutor) asyncConfig.retrievalKeywordExecutor();

        try {
            stubFastDualRecall(30L, 15L);
            HybridRetrievalService isolatedService = new HybridRetrievalService(
                    embeddingService, qdrantVectorService, keywordSymbolRetriever,
                    rerankService, aiProperties, keywordPool, null, 2_000L);

            int totalParents = 20;
            CountDownLatch startGate = new CountDownLatch(1);
            CountDownLatch finished = new CountDownLatch(totalParents);
            AtomicInteger dualHitSuccessCount = new AtomicInteger(0);
            AtomicInteger failedCount = new AtomicInteger(0);

            // 一次性向 qaStreamExecutor（core=4, max=8, queue=64）压入 20 个并发问答父任务
            for (int i = 0; i < totalParents; i++) {
                final int idx = i;
                qaPool.execute(() -> {
                    try {
                        startGate.await(2, TimeUnit.SECONDS);
                        HybridRetrievalService.HybridRetrievalResult result = isolatedService.retrieve(
                                1L, "commit-iso", "question-" + idx, "java", 5);
                        if (result.vectorHitCount() == 1 && result.keywordHitCount() == 1) {
                            dualHitSuccessCount.incrementAndGet();
                        }
                    } catch (Throwable ex) {
                        failedCount.incrementAndGet();
                    } finally {
                        finished.countDown();
                    }
                });
            }
            startGate.countDown();

            boolean allDone = finished.await(5, TimeUnit.SECONDS);
            assertThat(allDone).isTrue();
            assertThat(failedCount.get()).isZero();
            assertThat(dualHitSuccessCount.get()).isEqualTo(totalParents);
        } finally {
            qaPool.shutdown();
            keywordPool.shutdown();
        }
    }

    @Test
    void shouldProveSamePoolStarvationAndBoundWaitWithTimeoutWhenPoolsAreShared() throws Exception {
        AsyncConfig asyncConfig = new AsyncConfig(new CodePulseProperties());
        ThreadPoolTaskExecutor sharedPool = (ThreadPoolTaskExecutor) asyncConfig.qaStreamExecutor();

        try {
            stubFastDualRecall(20L, 10L);
            // 对照组：刻意将父子任务塞进同一个有界线程池（core=4, queue=64），演示旧共池模式会饿死首批 4 个核心线程；
            // 同时验证新增的有界超时能在 150ms 后及时解除阻塞，不再永久死锁。
            HybridRetrievalService sharedPoolService = new HybridRetrievalService(
                    embeddingService, qdrantVectorService, keywordSymbolRetriever,
                    rerankService, aiProperties, sharedPool, null, 150L);

            int totalParents = 20;
            CountDownLatch finished = new CountDownLatch(totalParents);
            AtomicInteger keywordTimeoutDegradedCount = new AtomicInteger(0);

            for (int i = 0; i < totalParents; i++) {
                final int idx = i;
                sharedPool.execute(() -> {
                    try {
                        HybridRetrievalService.HybridRetrievalResult result = sharedPoolService.retrieve(
                                1L, "commit-shared", "question-" + idx, "java", 5);
                        if (result.keywordHitCount() == 0) {
                            keywordTimeoutDegradedCount.incrementAndGet();
                        }
                    } finally {
                        finished.countDown();
                    }
                });
            }

            boolean allDone = finished.await(5, TimeUnit.SECONDS);
            assertThat(allDone).isTrue();
            // 队列被前 16 个排队父任务占住，首批核心线程提交的子任务排在队尾被饿死直至超时降级
            assertThat(keywordTimeoutDegradedCount.get()).isGreaterThanOrEqualTo(4);
        } finally {
            sharedPool.shutdown();
        }
    }

    @Test
    void shouldDegradeKeywordRecallOnTimeoutAndNeverWriteCache() {
        AsyncConfig asyncConfig = new AsyncConfig(new CodePulseProperties());
        ThreadPoolTaskExecutor keywordPool = (ThreadPoolTaskExecutor) asyncConfig.retrievalKeywordExecutor();

        try {
            when(retrievalCacheService.resolveCacheKey(any(), anyString(), anyString(), any(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt()))
                    .thenReturn(Optional.of("codepulse:retrieval:cache:1:commit-to:v0:hash"));
            when(retrievalCacheService.get(anyString())).thenReturn(Optional.empty());
            when(retrievalCacheService.acquireLockOrAwaitCache(anyString()))
                    .thenReturn(RetrievalCacheService.LockOrCacheResult.timedOut());

            when(embeddingService.embedQuery(anyString())).thenReturn(new float[]{0.1f, 0.2f});
            when(qdrantVectorService.searchScoped(eq(1L), eq("commit-to"), any(), anyInt(), eq("java")))
                    .thenReturn(List.of(sampleVectorHit()));
            when(keywordSymbolRetriever.searchScoped(eq(1L), eq("commit-to"), anyString(), anyInt(), eq("java")))
                    .thenAnswer(invocation -> {
                        Thread.sleep(2_000L);
                        return List.of(sampleKeywordCandidate());
                    });
            when(rerankService.rerank(anyString(), anyList(), anyInt()))
                    .thenAnswer(invocation -> new ArrayList<>((List<RetrievedCodeCandidate>) invocation.getArgument(1)));

            HybridRetrievalService service = new HybridRetrievalService(
                    embeddingService, qdrantVectorService, keywordSymbolRetriever,
                    rerankService, aiProperties, keywordPool, retrievalCacheService, 120L);

            long startMs = System.currentTimeMillis();
            HybridRetrievalService.HybridRetrievalResult result = service.retrieve(1L, "commit-to", "slow query", "java", 5);
            long elapsedMs = System.currentTimeMillis() - startMs;

            assertThat(elapsedMs).isLessThan(1_000L);
            assertThat(result.vectorHitCount()).isEqualTo(1);
            assertThat(result.keywordHitCount()).isZero();
            assertThat(result.candidates()).hasSize(1);
            // 关键词召回超时属于降级结果，严禁写入缓存污染后续问答
            verify(retrievalCacheService, never()).put(anyString(), any());
        } finally {
            keywordPool.shutdown();
        }
    }

    @Test
    void shouldDegradeKeywordRecallWhenExecutorRejectsAndNeverWriteCache() {
        when(retrievalCacheService.resolveCacheKey(any(), anyString(), anyString(), any(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt()))
                .thenReturn(Optional.of("codepulse:retrieval:cache:1:commit-rej:v0:hash"));
        when(retrievalCacheService.get(anyString())).thenReturn(Optional.empty());
        when(retrievalCacheService.acquireLockOrAwaitCache(anyString()))
                .thenReturn(RetrievalCacheService.LockOrCacheResult.timedOut());

        when(embeddingService.embedQuery(anyString())).thenReturn(new float[]{0.1f, 0.2f});
        when(qdrantVectorService.searchScoped(eq(1L), eq("commit-rej"), any(), anyInt(), eq("java")))
                .thenReturn(List.of(sampleVectorHit()));
        when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenAnswer(invocation -> new ArrayList<>((List<RetrievedCodeCandidate>) invocation.getArgument(1)));

        Executor rejectingExecutor = command -> {
            throw new RejectedExecutionException("queue full");
        };

        HybridRetrievalService service = new HybridRetrievalService(
                embeddingService, qdrantVectorService, keywordSymbolRetriever,
                rerankService, aiProperties, rejectingExecutor, retrievalCacheService, 500L);

        HybridRetrievalService.HybridRetrievalResult result = service.retrieve(1L, "commit-rej", "busy query", "java", 5);

        assertThat(result.vectorHitCount()).isEqualTo(1);
        assertThat(result.keywordHitCount()).isZero();
        assertThat(result.candidates()).hasSize(1);
        verify(retrievalCacheService, never()).put(anyString(), any());
    }

    @Test
    void shouldEliminateStarvationTimeoutUnderFullQueue64ConcurrencyAndBoundLatencyUnderOverload() throws Exception {
        AsyncConfig asyncConfig = new AsyncConfig(new CodePulseProperties());
        ThreadPoolTaskExecutor isolatedQaPool = (ThreadPoolTaskExecutor) asyncConfig.qaStreamExecutor();
        ThreadPoolTaskExecutor isolatedKwPool = (ThreadPoolTaskExecutor) asyncConfig.retrievalKeywordExecutor();
        ThreadPoolTaskExecutor sharedPool = (ThreadPoolTaskExecutor) asyncConfig.qaStreamExecutor();

        try {
            stubFastDualRecall(25L, 15L);
            int fullQueueParents = 64; // 与 qaStreamExecutor queueCapacity=64 对齐

            // 1. 实验组：物理拆池，64 并发满队列下全部完成双路召回，0 死锁、0 关键词超时降级
            HybridRetrievalService isolatedService = new HybridRetrievalService(
                    embeddingService, qdrantVectorService, keywordSymbolRetriever,
                    rerankService, aiProperties, isolatedKwPool, null, 150L);
            CountDownLatch isoStart = new CountDownLatch(1);
            CountDownLatch isoDone = new CountDownLatch(fullQueueParents);
            AtomicInteger isoDualHits = new AtomicInteger(0);
            AtomicInteger isoKeywordDegraded = new AtomicInteger(0);
            List<Long> isoLatencies = new CopyOnWriteArrayList<>();

            for (int i = 0; i < fullQueueParents; i++) {
                final int idx = i;
                isolatedQaPool.execute(() -> {
                    try {
                        isoStart.await(2, TimeUnit.SECONDS);
                        long t0 = System.nanoTime();
                        HybridRetrievalService.HybridRetrievalResult res = isolatedService.retrieve(
                                1L, "commit-64-iso", "question-" + idx, "java", 5);
                        isoLatencies.add((System.nanoTime() - t0) / 1_000_000L);
                        if (res.vectorHitCount() == 1 && res.keywordHitCount() == 1) {
                            isoDualHits.incrementAndGet();
                        } else if (res.keywordHitCount() == 0) {
                            isoKeywordDegraded.incrementAndGet();
                        }
                    } catch (Throwable ignored) {
                        // 失败将在最终断言被捕获
                    } finally {
                        isoDone.countDown();
                    }
                });
            }
            isoStart.countDown();
            assertThat(isoDone.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(isoDualHits.get()).isEqualTo(fullQueueParents);
            assertThat(isoKeywordDegraded.get()).isZero();

            // 2. 对照组：父子共池，同等 64 并发满队列下首批被队列挤死，触发大量关键词超时降级
            HybridRetrievalService sharedService = new HybridRetrievalService(
                    embeddingService, qdrantVectorService, keywordSymbolRetriever,
                    rerankService, aiProperties, sharedPool, null, 150L);
            CountDownLatch sharedDone = new CountDownLatch(fullQueueParents);
            AtomicInteger sharedKeywordDegraded = new AtomicInteger(0);
            List<Long> sharedLatencies = new CopyOnWriteArrayList<>();

            for (int i = 0; i < fullQueueParents; i++) {
                final int idx = i;
                sharedPool.execute(() -> {
                    try {
                        long t0 = System.nanoTime();
                        HybridRetrievalService.HybridRetrievalResult res = sharedService.retrieve(
                                1L, "commit-64-shared", "question-" + idx, "java", 5);
                        sharedLatencies.add((System.nanoTime() - t0) / 1_000_000L);
                        if (res.keywordHitCount() == 0) {
                            sharedKeywordDegraded.incrementAndGet();
                        }
                    } finally {
                        sharedDone.countDown();
                    }
                });
            }
            assertThat(sharedDone.await(15, TimeUnit.SECONDS)).isTrue();
            // 共池满队列场景下超过一半任务的子任务在队尾被饿死直至超时降级
            assertThat(sharedKeywordDegraded.get()).isGreaterThanOrEqualTo(fullQueueParents / 2);

            List<Long> sortedIso = new ArrayList<>(isoLatencies);
            List<Long> sortedShared = new ArrayList<>(sharedLatencies);
            Collections.sort(sortedIso);
            Collections.sort(sortedShared);
            long isoP95 = sortedIso.get((int) Math.ceil(sortedIso.size() * 0.95) - 1);
            long sharedP95 = sortedShared.get((int) Math.ceil(sortedShared.size() * 0.95) - 1);
            assertThat(isoP95).isLessThan(sharedP95);
        } finally {
            isolatedQaPool.shutdown();
            isolatedKwPool.shutdown();
            sharedPool.shutdown();
        }
    }

    @Test
    void shouldWireDistinctExecutorQualifiersForQaParentAndKeywordChild() {
        AsyncConfig asyncConfig = new AsyncConfig(new CodePulseProperties());
        ThreadPoolTaskExecutor qaPool = (ThreadPoolTaskExecutor) asyncConfig.qaStreamExecutor();
        ThreadPoolTaskExecutor keywordPool = (ThreadPoolTaskExecutor) asyncConfig.retrievalKeywordExecutor();

        try {
            assertThat(qaPool).isNotSameAs(keywordPool);
            assertThat(qaPool.getThreadNamePrefix()).isEqualTo("cp-qa-");
            assertThat(keywordPool.getThreadNamePrefix()).isEqualTo("cp-retrieval-kw-");
            assertThat(findExecutorQualifier(ArchitectureQaService.class)).isEqualTo("qaStreamExecutor");
            assertThat(findExecutorQualifier(HybridRetrievalService.class)).isEqualTo("retrievalKeywordExecutor");
        } finally {
            qaPool.shutdown();
            keywordPool.shutdown();
        }
    }

    private String findExecutorQualifier(Class<?> clazz) {
        for (Constructor<?> ctor : clazz.getDeclaredConstructors()) {
            for (Parameter p : ctor.getParameters()) {
                Qualifier qualifier = p.getAnnotation(Qualifier.class);
                if (qualifier != null && Executor.class.isAssignableFrom(p.getType())) {
                    return qualifier.value();
                }
            }
        }
        return null;
    }

    private void stubFastDualRecall(long vectorSleepMs, long keywordSleepMs) {
        lenient().when(embeddingService.embedQuery(anyString())).thenAnswer(invocation -> {
            Thread.sleep(vectorSleepMs);
            return new float[]{0.1f, 0.2f};
        });
        lenient().when(qdrantVectorService.searchScoped(eq(1L), anyString(), any(), anyInt(), eq("java")))
                .thenReturn(List.of(sampleVectorHit()));
        lenient().when(keywordSymbolRetriever.searchScoped(eq(1L), anyString(), anyString(), anyInt(), eq("java")))
                .thenAnswer(invocation -> {
                    Thread.sleep(keywordSleepMs);
                    return List.of(sampleKeywordCandidate());
                });
        lenient().when(rerankService.rerank(anyString(), anyList(), anyInt()))
                .thenAnswer(invocation -> new ArrayList<>((List<RetrievedCodeCandidate>) invocation.getArgument(1)));
    }

    private QdrantSearchHit sampleVectorHit() {
        return new QdrantSearchHit(
                "pt-vec", 0.88d, 1L, "owner/demo", "commit-1",
                "src/Demo.java", "java", "METHOD", "handle",
                "com.demo.Demo#handle", "public void handle()",
                List.of(), List.of(), 10, 25, "public void handle() {}"
        );
    }

    private RetrievedCodeCandidate sampleKeywordCandidate() {
        return RetrievedCodeCandidate.builder()
                .pointId("pt-kw")
                .repoId(1L)
                .commitSha("commit-1")
                .filePath("src/Kw.java")
                .language("java")
                .symbolType("METHOD")
                .symbolName("search")
                .qualifiedName("com.demo.Kw#search")
                .signature("public void search()")
                .annotations(List.of())
                .calledSymbols(List.of())
                .startLine(30)
                .endLine(45)
                .content("public void search() {}")
                .keywordScore(8.5d)
                .keywordRank(1)
                .recallSources(Set.of("KEYWORD"))
                .build();
    }
}

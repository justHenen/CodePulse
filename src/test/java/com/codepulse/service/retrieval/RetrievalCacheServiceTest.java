package com.codepulse.service.retrieval;

import com.codepulse.config.AiProperties;
import com.codepulse.exception.BusinessException;
import com.codepulse.service.security.RedisMutexLock;
import com.codepulse.service.vector.EmbeddingService;
import com.codepulse.service.vector.QdrantSearchHit;
import com.codepulse.service.vector.QdrantVectorService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 混合检索 Redis 缓存与降级容错单元测试。
 */
@ExtendWith(MockitoExtension.class)
class RetrievalCacheServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Mock
    private StringRedisTemplate stringRedisTemplate;
    @Mock
    private ValueOperations<String, String> valueOperations;
    @Mock
    private RedisMutexLock redisMutexLock;
    @Mock
    private EmbeddingService embeddingService;
    @Mock
    private QdrantVectorService qdrantVectorService;
    @Mock
    private KeywordSymbolRetriever keywordSymbolRetriever;
    @Mock
    private SiliconFlowRerankService rerankService;

    private AiProperties aiProperties;
    private RetrievalCacheService cacheService;
    private HybridRetrievalService hybridRetrievalService;

    @BeforeEach
    void setUp() {
        aiProperties = new AiProperties();
        lenient().when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        cacheService = new RetrievalCacheService(stringRedisTemplate, redisMutexLock, objectMapper);
        hybridRetrievalService = new HybridRetrievalService(
                embeddingService,
                qdrantVectorService,
                keywordSymbolRetriever,
                rerankService,
                aiProperties,
                Runnable::run,
                cacheService
        );
    }

    @Test
    void shouldReturnCachedResultWithoutCallingUnderlyingRetrieversAndReportCacheReadCostMs() throws Exception {
        RetrievedCodeCandidate cachedCandidate = buildFullCandidate();
        HybridRetrievalService.HybridRetrievalResult stored = new HybridRetrievalService.HybridRetrievalResult(
                List.of(cachedCandidate), 1, 1, 1, 0.9123d, 9876L);
        String storedJson = objectMapper.writeValueAsString(stored);

        String verKey = cacheService.buildVersionKey(7L, "commit-abc");
        String cacheKey = cacheService.buildCacheKey(
                7L, "commit-abc", 2L, "分布式锁如何实现", "java",
                5, 20, 20, 60, 15);
        when(valueOperations.get(verKey)).thenReturn("2");
        when(valueOperations.get(cacheKey)).thenReturn(storedJson);

        HybridRetrievalService.HybridRetrievalResult actual = hybridRetrievalService.retrieve(
                7L, "commit-abc", "  分布式锁如何实现  ", " Java ", 5);

        assertThat(actual.candidates()).hasSize(1);
        assertThat(actual.candidates().get(0)).isEqualTo(cachedCandidate);
        assertThat(actual.vectorHitCount()).isEqualTo(1);
        assertThat(actual.keywordHitCount()).isEqualTo(1);
        assertThat(actual.fusedCandidateCount()).isEqualTo(1);
        assertThat(actual.maxRerankScore()).isEqualTo(0.9123d);
        assertThat(actual.cacheHit()).isTrue();
        // 命中缓存返回的 retrievalCostMs 必须反映本次读缓存耗时，而不是缓存中记录的旧检索耗时 9876ms
        assertThat(actual.retrievalCostMs()).isGreaterThanOrEqualTo(0L).isLessThan(5000L);

        verifyNoInteractions(embeddingService, qdrantVectorService, keywordSymbolRetriever, rerankService, redisMutexLock);
        verify(valueOperations, never()).set(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void shouldIsolateCacheKeysByCommitShaVersionTopKLanguageAndRetrievalConfig() {
        String base = cacheService.buildCacheKey(1L, "sha-aaa", 0L, "ApiTokenInterceptor", "java", 6, 20, 20, 60, 15);

        // 归一化等价：query 首尾空白、languageFilter 大小写与首尾空白
        String sameTrimmedQuery = cacheService.buildCacheKey(1L, "sha-aaa", 0L, "  ApiTokenInterceptor  ", " JAVA ", 6, 20, 20, 60, 15);
        assertThat(sameTrimmedQuery).isEqualTo(base);

        // 空语言过滤等价：null 与空白字符串
        String nullLang = cacheService.buildCacheKey(1L, "sha-aaa", 0L, "ApiTokenInterceptor", null, 6, 20, 20, 60, 15);
        String blankLang = cacheService.buildCacheKey(1L, "sha-aaa", 0L, "ApiTokenInterceptor", "   ", 6, 20, 20, 60, 15);
        assertThat(blankLang).isEqualTo(nullLang);
        assertThat(nullLang).isNotEqualTo(base);

        // 任意隔离维度或检索配置变化均不得串缓存
        String diffRepo = cacheService.buildCacheKey(2L, "sha-aaa", 0L, "ApiTokenInterceptor", "java", 6, 20, 20, 60, 15);
        String diffCommit = cacheService.buildCacheKey(1L, "sha-bbb", 0L, "ApiTokenInterceptor", "java", 6, 20, 20, 60, 15);
        String diffVersion = cacheService.buildCacheKey(1L, "sha-aaa", 1L, "ApiTokenInterceptor", "java", 6, 20, 20, 60, 15);
        String diffFinalTopK = cacheService.buildCacheKey(1L, "sha-aaa", 0L, "ApiTokenInterceptor", "java", 8, 20, 20, 60, 15);
        String diffVectorTopK = cacheService.buildCacheKey(1L, "sha-aaa", 0L, "ApiTokenInterceptor", "java", 6, 30, 20, 60, 15);
        String diffKeywordTopK = cacheService.buildCacheKey(1L, "sha-aaa", 0L, "ApiTokenInterceptor", "java", 6, 20, 30, 60, 15);
        String diffRrfK = cacheService.buildCacheKey(1L, "sha-aaa", 0L, "ApiTokenInterceptor", "java", 6, 20, 20, 40, 15);
        String diffRerankLimit = cacheService.buildCacheKey(1L, "sha-aaa", 0L, "ApiTokenInterceptor", "java", 6, 20, 20, 60, 10);
        String diffLang = cacheService.buildCacheKey(1L, "sha-aaa", 0L, "ApiTokenInterceptor", "python", 6, 20, 20, 60, 15);
        String diffQueryCase = cacheService.buildCacheKey(1L, "sha-aaa", 0L, "apitokeninterceptor", "java", 6, 20, 20, 60, 15);

        Set<String> distinctKeys = Set.of(
                base, diffRepo, diffCommit, diffVersion, diffFinalTopK,
                diffVectorTopK, diffKeywordTopK, diffRrfK, diffRerankLimit, diffLang, diffQueryCase);
        assertThat(distinctKeys).hasSize(11);
    }

    @Test
    void shouldNotHitOldVersionCacheAfterIndexVersionBumps() throws Exception {
        String verKey = cacheService.buildVersionKey(7L, "commit-same");
        String v1Key = cacheService.buildCacheKey(7L, "commit-same", 1L, "如何加锁", null, 6, 20, 20, 60, 15);
        RedisMutexLock.LockHandle handle = new RedisMutexLock.LockHandle(cacheService.buildLockKey(v1Key), "tok-v1");

        // 版本号已递增到 1，即使旧版本 v0 仍在 Redis 中也不会被读取
        when(valueOperations.get(verKey)).thenReturn("1");
        when(valueOperations.get(v1Key)).thenReturn(null);
        when(redisMutexLock.tryLock(eq(cacheService.buildLockKey(v1Key)), any(Duration.class), any(Duration.class)))
                .thenReturn(handle);
        stubSuccessfulUnderlyingRetrieval(7L, "commit-same", "如何加锁", null);

        HybridRetrievalService.HybridRetrievalResult result = hybridRetrievalService.retrieve(
                7L, "commit-same", "如何加锁", null, 6);

        assertThat(result.candidates()).hasSize(1);
        assertThat(result.cacheHit()).isFalse();
        verify(valueOperations).set(eq(v1Key), anyString(), any(Duration.class));
        verify(redisMutexLock).unlock(handle);
    }

    @Test
    void shouldCacheEmptyNormalResultWithShortTtl() throws Exception {
        String verKey = cacheService.buildVersionKey(7L, "commit-empty");
        String cacheKey = cacheService.buildCacheKey(7L, "commit-empty", 0L, "不存在的模块", null, 6, 20, 20, 60, 15);
        RedisMutexLock.LockHandle handle = new RedisMutexLock.LockHandle(cacheService.buildLockKey(cacheKey), "tok-empty");

        when(valueOperations.get(verKey)).thenReturn(null);
        when(valueOperations.get(cacheKey)).thenReturn(null);
        when(redisMutexLock.tryLock(eq(cacheService.buildLockKey(cacheKey)), any(Duration.class), any(Duration.class)))
                .thenReturn(handle);
        when(embeddingService.embedQuery("不存在的模块")).thenReturn(new float[]{0.1f, 0.2f});
        when(qdrantVectorService.searchScoped(eq(7L), eq("commit-empty"), any(), anyInt(), isNull()))
                .thenReturn(List.of());
        when(keywordSymbolRetriever.searchScoped(7L, "commit-empty", "不存在的模块", 20, null))
                .thenReturn(List.of());

        HybridRetrievalService.HybridRetrievalResult result = hybridRetrievalService.retrieve(
                7L, "commit-empty", "不存在的模块", null, 6);

        assertThat(result.candidates()).isEmpty();
        ArgumentCaptor<Duration> ttlCaptor = ArgumentCaptor.forClass(Duration.class);
        ArgumentCaptor<String> jsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(valueOperations).set(eq(cacheKey), jsonCaptor.capture(), ttlCaptor.capture());

        long ttlSeconds = ttlCaptor.getValue().toSeconds();
        assertThat(ttlSeconds)
                .isGreaterThanOrEqualTo(RetrievalCacheService.EMPTY_TTL_BASE_SECONDS)
                .isLessThanOrEqualTo(RetrievalCacheService.EMPTY_TTL_BASE_SECONDS + RetrievalCacheService.EMPTY_TTL_JITTER_SECONDS);
        HybridRetrievalService.HybridRetrievalResult serialized = objectMapper.readValue(
                jsonCaptor.getValue(), HybridRetrievalService.HybridRetrievalResult.class);
        assertThat(serialized.candidates()).isEmpty();
        verify(redisMutexLock).unlock(handle);
    }

    @Test
    void shouldCacheNormalNonEmptyResultWithThirtyMinuteJitteredTtl() throws Exception {
        String verKey = cacheService.buildVersionKey(7L, "commit-ok");
        String cacheKey = cacheService.buildCacheKey(7L, "commit-ok", 0L, "鉴权拦截器", "java", 6, 20, 20, 60, 15);
        RedisMutexLock.LockHandle handle = new RedisMutexLock.LockHandle(cacheService.buildLockKey(cacheKey), "tok-ok");

        when(valueOperations.get(verKey)).thenReturn(null);
        when(valueOperations.get(cacheKey)).thenReturn(null);
        when(redisMutexLock.tryLock(eq(cacheService.buildLockKey(cacheKey)), any(Duration.class), any(Duration.class)))
                .thenReturn(handle);
        stubSuccessfulUnderlyingRetrieval(7L, "commit-ok", "鉴权拦截器", "java");

        HybridRetrievalService.HybridRetrievalResult result = hybridRetrievalService.retrieve(
                7L, "commit-ok", "鉴权拦截器", "java", 6);

        assertThat(result.candidates()).hasSize(1);
        ArgumentCaptor<Duration> ttlCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(valueOperations).set(eq(cacheKey), anyString(), ttlCaptor.capture());

        long ttlSeconds = ttlCaptor.getValue().toSeconds();
        assertThat(ttlSeconds)
                .isGreaterThanOrEqualTo(RetrievalCacheService.DATA_TTL_BASE_SECONDS)
                .isLessThanOrEqualTo(RetrievalCacheService.DATA_TTL_BASE_SECONDS + RetrievalCacheService.DATA_TTL_JITTER_SECONDS);
        verify(redisMutexLock).unlock(handle);
    }

    @Test
    void shouldNeverCacheWhenVectorRecallDegrades() throws Exception {
        String verKey = cacheService.buildVersionKey(7L, "commit-vdeg");
        String cacheKey = cacheService.buildCacheKey(7L, "commit-vdeg", 0L, "限流器", null, 6, 20, 20, 60, 15);
        RedisMutexLock.LockHandle handle = new RedisMutexLock.LockHandle(cacheService.buildLockKey(cacheKey), "tok-vdeg");

        when(valueOperations.get(verKey)).thenReturn(null);
        when(valueOperations.get(cacheKey)).thenReturn(null);
        when(redisMutexLock.tryLock(eq(cacheService.buildLockKey(cacheKey)), any(Duration.class), any(Duration.class)))
                .thenReturn(handle);

        when(embeddingService.embedQuery("限流器")).thenThrow(new BusinessException(502, "Embedding 上游超时"));
        RetrievedCodeCandidate kwCandidate = RetrievedCodeCandidate.builder()
                .pointId("pt-kw").repoId(7L).commitSha("commit-vdeg").filePath("RateLimit.java")
                .language("java").symbolType("METHOD").symbolName("check").startLine(10).endLine(25)
                .content("check();").keywordScore(8.5d).keywordRank(1).recallSources(new LinkedHashSet<>(List.of("KEYWORD")))
                .build();
        when(keywordSymbolRetriever.searchScoped(7L, "commit-vdeg", "限流器", 20, null))
                .thenReturn(List.of(kwCandidate));
        when(rerankService.rerank(eq("限流器"), anyList(), eq(6))).thenAnswer(inv -> {
            List<RetrievedCodeCandidate> fused = inv.getArgument(1);
            fused.get(0).setRerankScore(0.82d);
            return fused;
        });

        HybridRetrievalService.HybridRetrievalResult result = hybridRetrievalService.retrieve(
                7L, "commit-vdeg", "限流器", null, 6);

        assertThat(result.candidates()).hasSize(1);
        assertThat(result.vectorHitCount()).isZero();
        assertThat(result.keywordHitCount()).isEqualTo(1);
        verify(valueOperations, never()).set(anyString(), anyString(), any(Duration.class));
        verify(redisMutexLock).unlock(handle);
    }

    @Test
    void shouldNeverCacheWhenKeywordRecallDegradesWithOrWithoutVectorHits() throws Exception {
        // 场景 A：关键词路抛异常降级、向量路正常命中 -> 不写缓存
        String verKeyA = cacheService.buildVersionKey(7L, "commit-kdeg-a");
        String cacheKeyA = cacheService.buildCacheKey(7L, "commit-kdeg-a", 0L, "锁实现", null, 6, 20, 20, 60, 15);
        RedisMutexLock.LockHandle handleA = new RedisMutexLock.LockHandle(cacheService.buildLockKey(cacheKeyA), "tok-kdeg-a");

        when(valueOperations.get(verKeyA)).thenReturn(null);
        when(valueOperations.get(cacheKeyA)).thenReturn(null);
        when(redisMutexLock.tryLock(eq(cacheService.buildLockKey(cacheKeyA)), any(Duration.class), any(Duration.class)))
                .thenReturn(handleA);
        when(embeddingService.embedQuery("锁实现")).thenReturn(new float[]{0.1f, 0.2f});
        when(qdrantVectorService.searchScoped(eq(7L), eq("commit-kdeg-a"), any(), anyInt(), isNull()))
                .thenReturn(List.of(sampleQdrantHit(7L, "commit-kdeg-a")));
        when(keywordSymbolRetriever.searchScoped(7L, "commit-kdeg-a", "锁实现", 20, null))
                .thenThrow(new RuntimeException("MySQL connection reset"));
        when(rerankService.rerank(eq("锁实现"), anyList(), eq(6))).thenAnswer(inv -> {
            List<RetrievedCodeCandidate> fused = inv.getArgument(1);
            fused.get(0).setRerankScore(0.75d);
            return fused;
        });

        HybridRetrievalService.HybridRetrievalResult resultA = hybridRetrievalService.retrieve(
                7L, "commit-kdeg-a", "锁实现", null, 6);

        assertThat(resultA.candidates()).hasSize(1);
        assertThat(resultA.keywordHitCount()).isZero();
        verify(valueOperations, never()).set(eq(cacheKeyA), anyString(), any(Duration.class));
        verify(redisMutexLock).unlock(handleA);

        // 场景 B：关键词路抛异常降级、向量路也返回空 -> 虽为空结果，但因已降级严禁写入空缓存
        String verKeyB = cacheService.buildVersionKey(7L, "commit-kdeg-b");
        String cacheKeyB = cacheService.buildCacheKey(7L, "commit-kdeg-b", 0L, "锁实现空", null, 6, 20, 20, 60, 15);
        RedisMutexLock.LockHandle handleB = new RedisMutexLock.LockHandle(cacheService.buildLockKey(cacheKeyB), "tok-kdeg-b");

        when(valueOperations.get(verKeyB)).thenReturn(null);
        when(valueOperations.get(cacheKeyB)).thenReturn(null);
        when(redisMutexLock.tryLock(eq(cacheService.buildLockKey(cacheKeyB)), any(Duration.class), any(Duration.class)))
                .thenReturn(handleB);
        when(embeddingService.embedQuery("锁实现空")).thenReturn(new float[]{0.1f, 0.2f});
        when(qdrantVectorService.searchScoped(eq(7L), eq("commit-kdeg-b"), any(), anyInt(), isNull()))
                .thenReturn(List.of());
        when(keywordSymbolRetriever.searchScoped(7L, "commit-kdeg-b", "锁实现空", 20, null))
                .thenThrow(new RuntimeException("MySQL connection reset"));

        HybridRetrievalService.HybridRetrievalResult resultB = hybridRetrievalService.retrieve(
                7L, "commit-kdeg-b", "锁实现空", null, 6);

        assertThat(resultB.candidates()).isEmpty();
        verify(valueOperations, never()).set(eq(cacheKeyB), anyString(), any(Duration.class));
        verify(redisMutexLock).unlock(handleB);
    }

    @Test
    void shouldNeverCacheWhenRerankDegradesToRrf() throws Exception {
        String verKey = cacheService.buildVersionKey(7L, "commit-rdeg");
        String cacheKey = cacheService.buildCacheKey(7L, "commit-rdeg", 0L, "索引状态机", null, 6, 20, 20, 60, 15);
        RedisMutexLock.LockHandle handle = new RedisMutexLock.LockHandle(cacheService.buildLockKey(cacheKey), "tok-rdeg");

        when(valueOperations.get(verKey)).thenReturn(null);
        when(valueOperations.get(cacheKey)).thenReturn(null);
        when(redisMutexLock.tryLock(eq(cacheService.buildLockKey(cacheKey)), any(Duration.class), any(Duration.class)))
                .thenReturn(handle);
        when(embeddingService.embedQuery("索引状态机")).thenReturn(new float[]{0.1f, 0.2f});
        when(qdrantVectorService.searchScoped(eq(7L), eq("commit-rdeg"), any(), anyInt(), isNull()))
                .thenReturn(List.of(sampleQdrantHit(7L, "commit-rdeg")));
        when(keywordSymbolRetriever.searchScoped(7L, "commit-rdeg", "索引状态机", 20, null))
                .thenReturn(List.of());
        when(rerankService.rerank(eq("索引状态机"), anyList(), eq(6)))
                .thenThrow(new BusinessException(502, "Rerank HTTP 502"));

        HybridRetrievalService.HybridRetrievalResult result = hybridRetrievalService.retrieve(
                7L, "commit-rdeg", "索引状态机", null, 6);

        assertThat(result.candidates()).hasSize(1);
        assertThat(result.maxRerankScore()).isZero();
        verify(valueOperations, never()).set(anyString(), anyString(), any(Duration.class));
        verify(redisMutexLock).unlock(handle);
    }

    @Test
    void shouldFallbackToOriginalRetrievalWhenRedisFailsOrJsonIsCorrupted() throws Exception {
        // 1. 版本号查询抛 Redis 异常：直接跳过缓存走原检索流程
        String verKey1 = cacheService.buildVersionKey(7L, "commit-err1");
        when(valueOperations.get(verKey1)).thenThrow(new RuntimeException("Redis connection refused"));
        stubSuccessfulUnderlyingRetrieval(7L, "commit-err1", "问题一", null);

        HybridRetrievalService.HybridRetrievalResult r1 = hybridRetrievalService.retrieve(
                7L, "commit-err1", "问题一", null, 6);
        assertThat(r1.candidates()).hasSize(1);
        verifyNoInteractions(redisMutexLock);

        // 2. 缓存内容 JSON 损坏 + 写缓存抛异常：平滑降级走原检索并返回正常结果
        String verKey2 = cacheService.buildVersionKey(7L, "commit-err2");
        String cacheKey2 = cacheService.buildCacheKey(7L, "commit-err2", 0L, "问题二", null, 6, 20, 20, 60, 15);
        RedisMutexLock.LockHandle handle2 = new RedisMutexLock.LockHandle(cacheService.buildLockKey(cacheKey2), "tok-err2");

        when(valueOperations.get(verKey2)).thenReturn("0");
        when(valueOperations.get(cacheKey2)).thenReturn("{corrupted-json", "{corrupted-json");
        when(redisMutexLock.tryLock(eq(cacheService.buildLockKey(cacheKey2)), any(Duration.class), any(Duration.class)))
                .thenReturn(handle2);
        stubSuccessfulUnderlyingRetrieval(7L, "commit-err2", "问题二", null);
        doThrow(new RuntimeException("Redis READONLY"))
                .when(valueOperations).set(eq(cacheKey2), anyString(), any(Duration.class));

        HybridRetrievalService.HybridRetrievalResult r2 = hybridRetrievalService.retrieve(
                7L, "commit-err2", "问题二", null, 6);
        assertThat(r2.candidates()).hasSize(1);
        verify(redisMutexLock).unlock(handle2);

        // 3. 读缓存 GET 抛 Redis 异常且加锁抛异常：平滑降级走原检索并返回正常结果
        String verKey3 = cacheService.buildVersionKey(7L, "commit-err3");
        String cacheKey3 = cacheService.buildCacheKey(7L, "commit-err3", 0L, "问题三", null, 6, 20, 20, 60, 15);
        when(valueOperations.get(verKey3)).thenReturn("0");
        when(valueOperations.get(cacheKey3)).thenThrow(new RuntimeException("Redis read timeout"));
        when(redisMutexLock.tryLock(eq(cacheService.buildLockKey(cacheKey3)), any(Duration.class), any(Duration.class)))
                .thenThrow(new RuntimeException("Redis lock error"));
        stubSuccessfulUnderlyingRetrieval(7L, "commit-err3", "问题三", null);

        HybridRetrievalService.HybridRetrievalResult r3 = hybridRetrievalService.retrieve(
                7L, "commit-err3", "问题三", null, 6);
        assertThat(r3.candidates()).hasSize(1);
    }

    @Test
    void shouldReturnCachedResultOnDoubleCheckAfterAcquiringLockWithoutCallingRetrievers() throws Exception {
        RetrievedCodeCandidate cachedCandidate = buildFullCandidate();
        HybridRetrievalService.HybridRetrievalResult stored = new HybridRetrievalService.HybridRetrievalResult(
                List.of(cachedCandidate), 1, 1, 1, 0.8888d, 4321L);
        String storedJson = objectMapper.writeValueAsString(stored);

        String verKey = cacheService.buildVersionKey(7L, "commit-dc");
        String cacheKey = cacheService.buildCacheKey(7L, "commit-dc", 0L, "热点问题", null, 6, 20, 20, 60, 15);
        RedisMutexLock.LockHandle handle = new RedisMutexLock.LockHandle(cacheService.buildLockKey(cacheKey), "tok-dc");

        when(valueOperations.get(verKey)).thenReturn("0");
        // 第一次查未命中，拿到锁后二次检查命中
        when(valueOperations.get(cacheKey)).thenReturn(null, storedJson);
        when(redisMutexLock.tryLock(eq(cacheService.buildLockKey(cacheKey)), any(Duration.class), any(Duration.class)))
                .thenReturn(handle);

        HybridRetrievalService.HybridRetrievalResult result = hybridRetrievalService.retrieve(
                7L, "commit-dc", "热点问题", null, 6);

        assertThat(result.candidates()).containsExactly(cachedCandidate);
        assertThat(result.maxRerankScore()).isEqualTo(0.8888d);
        assertThat(result.cacheHit()).isTrue();
        assertThat(result.retrievalCostMs()).isGreaterThanOrEqualTo(0L).isLessThan(4321L);

        verifyNoInteractions(embeddingService, qdrantVectorService, keywordSymbolRetriever, rerankService);
        verify(valueOperations, times(2)).get(cacheKey);
        verify(valueOperations, never()).set(anyString(), anyString(), any(Duration.class));
        verify(redisMutexLock).unlock(handle);
    }

    @Test
    void shouldExecuteRetrievalDirectlyWhenLockWaitTimesOut() throws Exception {
        // 使用短等锁超时构造器快速验证等锁超时且缓存仍为空时平滑回源
        RetrievalCacheService fastTimeoutCache = new RetrievalCacheService(
                stringRedisTemplate, redisMutexLock, objectMapper, Duration.ofMillis(60), 15L);
        HybridRetrievalService fastTimeoutService = new HybridRetrievalService(
                embeddingService, qdrantVectorService, keywordSymbolRetriever,
                rerankService, aiProperties, Runnable::run, fastTimeoutCache);

        String verKey = fastTimeoutCache.buildVersionKey(7L, "commit-timeout");
        String cacheKey = fastTimeoutCache.buildCacheKey(7L, "commit-timeout", 0L, "并发热点", null, 6, 20, 20, 60, 15);

        when(valueOperations.get(verKey)).thenReturn("0");
        when(valueOperations.get(cacheKey)).thenReturn(null);
        // 持续拿不到锁，直至超时
        when(redisMutexLock.tryLock(eq(fastTimeoutCache.buildLockKey(cacheKey)), any(Duration.class), any(Duration.class)))
                .thenReturn(null);
        stubSuccessfulUnderlyingRetrieval(7L, "commit-timeout", "并发热点", null);

        HybridRetrievalService.HybridRetrievalResult result = fastTimeoutService.retrieve(
                7L, "commit-timeout", "并发热点", null, 6);

        assertThat(result.candidates()).hasSize(1);
        assertThat(result.cacheHit()).isFalse();
        verify(redisMutexLock, never()).unlock(any());
    }

    @Test
    void shouldReturnCachedResultDuringLockWaitWithoutAcquiringLockConvoy() throws Exception {
        RetrievalCacheService fastWaitCache = new RetrievalCacheService(
                stringRedisTemplate, redisMutexLock, objectMapper, Duration.ofMillis(200), 10L);
        HybridRetrievalService fastWaitService = new HybridRetrievalService(
                embeddingService, qdrantVectorService, keywordSymbolRetriever,
                rerankService, aiProperties, Runnable::run, fastWaitCache);

        RetrievedCodeCandidate cachedCandidate = buildFullCandidate();
        HybridRetrievalService.HybridRetrievalResult stored = new HybridRetrievalService.HybridRetrievalResult(
                List.of(cachedCandidate), 1, 1, 1, 0.9012d, 320L);
        String storedJson = objectMapper.writeValueAsString(stored);

        String verKey = fastWaitCache.buildVersionKey(7L, "commit-convoy");
        String cacheKey = fastWaitCache.buildCacheKey(7L, "commit-convoy", 0L, "高并发热点", null, 6, 20, 20, 60, 15);

        when(valueOperations.get(verKey)).thenReturn("0");
        // 首次未命中；等锁退避 10ms 后首线程已写入缓存，直接并发命中返回，不争抢锁
        when(valueOperations.get(cacheKey)).thenReturn(null, storedJson);
        when(redisMutexLock.tryLock(eq(fastWaitCache.buildLockKey(cacheKey)), any(Duration.class), any(Duration.class)))
                .thenReturn(null);

        HybridRetrievalService.HybridRetrievalResult result = fastWaitService.retrieve(
                7L, "commit-convoy", "高并发热点", null, 6);

        assertThat(result.candidates()).containsExactly(cachedCandidate);
        assertThat(result.cacheHit()).isTrue();
        verifyNoInteractions(embeddingService, qdrantVectorService, keywordSymbolRetriever, rerankService);
        verify(redisMutexLock, never()).unlock(any());
    }

    @Test
    void shouldRoundTripFullHybridRetrievalResultJsonWithoutDataLoss() throws Exception {
        RetrievedCodeCandidate fullCandidate = buildFullCandidate();
        RetrievedCodeCandidate nullableCandidate = RetrievedCodeCandidate.builder()
                .pointId("pt-null-fields")
                .repoId(7L)
                .commitSha("commit-json")
                .filePath("README.md")
                .language("markdown")
                .symbolType("SECTION")
                .symbolName("Overview")
                .qualifiedName("README.md#Overview")
                .signature("# Overview")
                .annotations(List.of())
                .calledSymbols(List.of())
                .startLine(1)
                .endLine(12)
                .content("# Overview\nCodePulse")
                .vectorScore(null)
                .vectorRank(null)
                .keywordScore(6.25d)
                .keywordRank(2)
                .rrfScore(0.0161d)
                .rerankScore(null)
                .recallSources(new LinkedHashSet<>(List.of("KEYWORD")))
                .build();

        HybridRetrievalService.HybridRetrievalResult original = new HybridRetrievalService.HybridRetrievalResult(
                List.of(fullCandidate, nullableCandidate), 2, 1, 2, 0.9123d, 350L);

        String json = objectMapper.writeValueAsString(original);
        HybridRetrievalService.HybridRetrievalResult restored = objectMapper.readValue(
                json, HybridRetrievalService.HybridRetrievalResult.class);

        assertThat(restored).isEqualTo(original);
        assertThat(restored.candidates()).hasSize(2);
        assertThat(restored.cacheHit()).isFalse();

        // 验证兼容旧格式缓存 JSON（不含 cacheHit 字段）
        String legacyJson = """
                {"candidates":[],"vectorHitCount":0,"keywordHitCount":0,"fusedCandidateCount":0,"maxRerankScore":0.0,"retrievalCostMs":42}
                """;
        HybridRetrievalService.HybridRetrievalResult legacyRestored = objectMapper.readValue(
                legacyJson, HybridRetrievalService.HybridRetrievalResult.class);
        assertThat(legacyRestored.candidates()).isEmpty();
        assertThat(legacyRestored.retrievalCostMs()).isEqualTo(42L);
        assertThat(legacyRestored.cacheHit()).isFalse();

        RetrievedCodeCandidate restoredFull = restored.candidates().get(0);
        assertThat(restoredFull.getPointId()).isEqualTo(fullCandidate.getPointId());
        assertThat(restoredFull.getRepoId()).isEqualTo(fullCandidate.getRepoId());
        assertThat(restoredFull.getCommitSha()).isEqualTo(fullCandidate.getCommitSha());
        assertThat(restoredFull.getFilePath()).isEqualTo(fullCandidate.getFilePath());
        assertThat(restoredFull.getLanguage()).isEqualTo(fullCandidate.getLanguage());
        assertThat(restoredFull.getSymbolType()).isEqualTo(fullCandidate.getSymbolType());
        assertThat(restoredFull.getSymbolName()).isEqualTo(fullCandidate.getSymbolName());
        assertThat(restoredFull.getQualifiedName()).isEqualTo(fullCandidate.getQualifiedName());
        assertThat(restoredFull.getSignature()).isEqualTo(fullCandidate.getSignature());
        assertThat(restoredFull.getAnnotations()).containsExactly("@Override", "@Transactional");
        assertThat(restoredFull.getCalledSymbols()).containsExactly("redisMutexLock.tryLock", "stringRedisTemplate.opsForValue");
        assertThat(restoredFull.getStartLine()).isEqualTo(42);
        assertThat(restoredFull.getEndLine()).isEqualTo(88);
        assertThat(restoredFull.getContent()).isEqualTo(fullCandidate.getContent());
        assertThat(restoredFull.getVectorScore()).isEqualTo(0.8765d);
        assertThat(restoredFull.getVectorRank()).isEqualTo(1);
        assertThat(restoredFull.getKeywordScore()).isEqualTo(12.3456d);
        assertThat(restoredFull.getKeywordRank()).isEqualTo(1);
        assertThat(restoredFull.getRrfScore()).isEqualTo(0.0328d);
        assertThat(restoredFull.getRerankScore()).isEqualTo(0.9123d);
        assertThat(restoredFull.getRecallSources()).containsExactlyInAnyOrder("VECTOR", "KEYWORD");

        RetrievedCodeCandidate restoredNullable = restored.candidates().get(1);
        assertThat(restoredNullable.getVectorScore()).isNull();
        assertThat(restoredNullable.getVectorRank()).isNull();
        assertThat(restoredNullable.getRerankScore()).isNull();
        assertThat(restoredNullable.getRecallSources()).containsExactly("KEYWORD");
    }

    @Test
    void shouldBumpIndexVersionWithTtlMuchGreaterThanMaxDataTtlAndSwallowRedisErrors() {
        String verKey = cacheService.buildVersionKey(10L, "commit-123456");
        when(valueOperations.increment(verKey)).thenReturn(1L);

        cacheService.bumpIndexVersion(10L, "commit-123456");

        verify(valueOperations).increment(verKey);
        verify(stringRedisTemplate).expire(verKey, RetrievalCacheService.VERSION_TTL);
        long maxDataTtlSeconds = RetrievalCacheService.DATA_TTL_BASE_SECONDS + RetrievalCacheService.DATA_TTL_JITTER_SECONDS;
        assertThat(RetrievalCacheService.VERSION_TTL.toSeconds()).isGreaterThan(maxDataTtlSeconds * 10);

        // Redis 异常时仅记告警，不向上抛出
        when(valueOperations.increment(verKey)).thenThrow(new RuntimeException("Redis down"));
        cacheService.bumpIndexVersion(10L, "commit-123456");
    }

    private void stubSuccessfulUnderlyingRetrieval(Long repoId, String commitSha, String query, String lang) {
        when(embeddingService.embedQuery(query)).thenReturn(new float[]{0.1f, 0.2f});
        when(qdrantVectorService.searchScoped(eq(repoId), eq(commitSha), any(), anyInt(), eq(lang)))
                .thenReturn(List.of(sampleQdrantHit(repoId, commitSha)));
        when(keywordSymbolRetriever.searchScoped(repoId, commitSha, query, 20, lang))
                .thenReturn(List.of());
        when(rerankService.rerank(eq(query), anyList(), eq(6))).thenAnswer(inv -> {
            List<RetrievedCodeCandidate> fused = inv.getArgument(1);
            fused.get(0).setRerankScore(0.89d);
            return fused;
        });
    }

    private QdrantSearchHit sampleQdrantHit(Long repoId, String commitSha) {
        return new QdrantSearchHit(
                "pt-1", 0.88d, repoId, "owner/repo", commitSha,
                "src/LockService.java", "java", "METHOD", "executeWithLock",
                "com.demo.LockService#executeWithLock", "public void executeWithLock()",
                List.of("@Override"), List.of("tryLock"), 15, 40, "lock.tryLock();"
        );
    }

    private RetrievedCodeCandidate buildFullCandidate() {
        Set<String> sources = new LinkedHashSet<>();
        sources.add("VECTOR");
        sources.add("KEYWORD");
        return RetrievedCodeCandidate.builder()
                .pointId("pt-full-1")
                .repoId(7L)
                .commitSha("commit-abc")
                .filePath("src/main/java/com/codepulse/service/security/RedisMutexLock.java")
                .language("java")
                .symbolType("METHOD")
                .symbolName("tryLock")
                .qualifiedName("com.codepulse.service.security.RedisMutexLock#tryLock")
                .signature("public LockHandle tryLock(String lockKey, Duration waitTime, Duration leaseTtl)")
                .annotations(List.of("@Override", "@Transactional"))
                .calledSymbols(List.of("redisMutexLock.tryLock", "stringRedisTemplate.opsForValue"))
                .startLine(42)
                .endLine(88)
                .content("Boolean acquired = stringRedisTemplate.opsForValue().setIfAbsent(lockKey, token, leaseTtl);")
                .vectorScore(0.8765d)
                .vectorRank(1)
                .keywordScore(12.3456d)
                .keywordRank(1)
                .rrfScore(0.0328d)
                .rerankScore(0.9123d)
                .recallSources(sources)
                .build();
    }
}

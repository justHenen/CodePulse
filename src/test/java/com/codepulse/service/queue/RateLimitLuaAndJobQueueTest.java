package com.codepulse.service.queue;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.entity.IndexJob;
import com.codepulse.exception.BusinessException;
import com.codepulse.mapper.IndexJobMapper;
import com.codepulse.mapper.PrReviewRecordMapper;
import com.codepulse.mapper.RepoProjectMapper;
import com.codepulse.service.event.TaskEventService;
import com.codepulse.service.security.RateLimitAndQuotaService;
import com.codepulse.service.security.RedisMutexLock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Redis Lua 限流/双 Key 原子额度退额、短提交锁与心跳硬超时/优雅停机无损回队单元测试。
 */
@ExtendWith(MockitoExtension.class)
class RateLimitLuaAndJobQueueTest {

    @Mock
    private StringRedisTemplate stringRedisTemplate;
    @Mock
    private ValueOperations<String, String> valueOps;
    @Mock
    private IndexJobMapper indexJobMapper;
    @Mock
    private PrReviewRecordMapper prReviewRecordMapper;
    @Mock
    private RepoProjectMapper repoProjectMapper;
    @Mock
    private TransactionTemplate transactionTemplate;
    @Mock
    private TaskEventService taskEventService;
    @Mock
    private JobQueueWakeupPublisher wakeupPublisher;

    @Test
    @SuppressWarnings("unchecked")
    void shouldEnforceLuaSlidingWindowAndAtomicDailyQuotaWithRefund() {
        CodePulseProperties props = new CodePulseProperties();
        RateLimitAndQuotaService service = new RateLimitAndQuotaService(stringRedisTemplate, props);

        // 1. 滑动窗口放行与拦截
        when(stringRedisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenReturn(1L, 0L);
        service.checkUserApiRateLimit(1L, RateLimitAndQuotaService.ApiRateBucket.QA_STREAM);
        assertThatThrownBy(() -> service.checkUserApiRateLimit(1L, RateLimitAndQuotaService.ApiRateBucket.QA_STREAM))
                .isInstanceOf(BusinessException.class)
                .extracting("code")
                .isEqualTo(429);

        // 2. 双 Key 原子扣减：成功返回日期，-1 全局超限，-2 单用户超限
        when(stringRedisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any()))
                .thenReturn(1L, -1L, -2L);
        String quotaDate = service.consumeDailyAiQuota(1L);
        assertThat(quotaDate).hasSize(8);

        assertThatThrownBy(() -> service.consumeDailyAiQuota(1L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("全局 AI 额度");
        assertThatThrownBy(() -> service.consumeDailyAiQuota(1L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("今日的 AI 分析额度");

        // 3. 按原始扣减日精准退额（跨零点仍定位原日期 Key）
        when(stringRedisTemplate.execute(any(RedisScript.class), eq(List.of(
                "codepulse:quota:ai:global:20261226", "codepulse:quota:ai:user:1:20261226"))))
                .thenReturn(1L);
        service.refundDailyAiQuota(1L, "20261226");
        verify(stringRedisTemplate).execute(any(RedisScript.class), eq(List.of(
                "codepulse:quota:ai:global:20261226", "codepulse:quota:ai:user:1:20261226")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldAcquireAndUnlockRedisMutexLockAtomically() throws Exception {
        RedisMutexLock lock = new RedisMutexLock(stringRedisTemplate);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(eq("lock:k1"), anyString(), eq(Duration.ofSeconds(10)))).thenReturn(true);

        RedisMutexLock.LockHandle handle = lock.tryLock("lock:k1", Duration.ofMillis(100), Duration.ofSeconds(10));
        assertThat(handle).isNotNull();
        assertThat(handle.lockKey()).isEqualTo("lock:k1");

        lock.unlock(handle);
        verify(stringRedisTemplate).execute(any(RedisScript.class), eq(List.of("lock:k1")), eq(handle.token()));
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldDeterministicallyTimeoutAndRequeueOnShutdown() {
        CodePulseProperties props = new CodePulseProperties();
        props.getQueue().setHeartbeatIntervalMs(60_000L);

        JobLeaseHeartbeatManager manager = new JobLeaseHeartbeatManager(
                indexJobMapper, prReviewRecordMapper, repoProjectMapper,
                transactionTemplate, taskEventService, wakeupPublisher, props
        );
        try {
            // 1. 验证优雅停机无损放回队列（不扣 attempt_count）
            when(indexJobMapper.requeueOnShutdownWithFence(eq("job-shut-1"), eq("w1"), eq(1L), anyString()))
                    .thenReturn(1);
            JobLeaseHeartbeatManager.LeaseHandle lease = manager.registerIndexLease(
                    "job-shut-1", 10L, "owner/demo", "sha1", "w1", 1L, new Thread());
            assertThat(manager.getActiveLeaseCount()).isEqualTo(1);

            manager.releaseAllRemainingOnShutdown();
            assertThat(manager.getActiveLeaseCount()).isEqualTo(0);
            assertThat(lease.isLost()).isTrue();
            verify(indexJobMapper).requeueOnShutdownWithFence(eq("job-shut-1"), eq("w1"), eq(1L), anyString());
            verify(wakeupPublisher).notifyIndexQueued();
        } finally {
            manager.shutdownScheduler();
        }

        // 2. 验证硬超时确定性收口为 FAILED 且递增 fence_token
        JobLeaseHeartbeatManager timeoutManager = new JobLeaseHeartbeatManager(
                indexJobMapper, prReviewRecordMapper, repoProjectMapper,
                transactionTemplate, taskEventService, wakeupPublisher, props
        );
        try {
            JobLeaseHeartbeatManager.LeaseHandle expired = new JobLeaseHeartbeatManager.LeaseHandle(
                    JobLeaseHeartbeatManager.JobType.INDEX,
                    "job-timeout-1", 10L, "owner/demo", "sha1", "w1", 3L,
                    new Thread(), Instant.now().minusSeconds(5), 600L);
            // 通过反射放入已超期句柄测试 tick 确定性超时逻辑
            when(transactionTemplate.execute(any())).thenAnswer(inv -> {
                TransactionCallback<?> cb = inv.getArgument(0);
                return cb.doInTransaction(null);
            });
            when(indexJobMapper.selectByJobIdForUpdate("job-timeout-1")).thenReturn(
                    IndexJob.builder().jobId("job-timeout-1").repoId(10L).activateVersion(false).build());
            when(indexJobMapper.markTimedOutWithFence(eq("job-timeout-1"), eq("w1"), eq(3L), anyString()))
                    .thenReturn(1);

            java.lang.reflect.Field f = JobLeaseHeartbeatManager.class.getDeclaredField("activeLeases");
            f.setAccessible(true);
            ((java.util.concurrent.ConcurrentHashMap<String, JobLeaseHeartbeatManager.LeaseHandle>) f.get(timeoutManager))
                    .put(expired.registryKey(), expired);

            timeoutManager.tickAllLeasesSafely();

            assertThat(expired.isTimedOut()).isTrue();
            assertThat(expired.isLost()).isTrue();
            verify(indexJobMapper).markTimedOutWithFence(eq("job-timeout-1"), eq("w1"), eq(3L), anyString());
            verify(taskEventService).publish(any());
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        } finally {
            timeoutManager.shutdownScheduler();
        }
    }
}

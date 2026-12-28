package com.codepulse.service.recovery;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.codepulse.config.CodePulseProperties;
import com.codepulse.dto.IndexJobEvent;
import com.codepulse.entity.IndexJob;
import com.codepulse.entity.PrReviewRecord;
import com.codepulse.entity.RepoProject;
import com.codepulse.enums.IndexJobStage;
import com.codepulse.enums.RepoStatus;
import com.codepulse.exception.BusinessException;
import com.codepulse.mapper.IndexJobMapper;
import com.codepulse.mapper.PrReviewRecordMapper;
import com.codepulse.mapper.RepoProjectMapper;
import com.codepulse.service.auth.PasswordHasher;
import com.codepulse.service.event.TaskEventService;
import com.codepulse.service.queue.JobQueueWakeupPublisher;
import com.codepulse.service.security.AiConcurrencyGuard;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 租约过期故障转移与僵死回收、AI 双通道并发信号量隔离及慢哈希口令安全单元测试。
 */
@ExtendWith(MockitoExtension.class)
class StaleJobRecoveryAndConcurrencyGuardTest {

    @Mock
    private IndexJobMapper indexJobMapper;
    @Mock
    private RepoProjectMapper repoProjectMapper;
    @Mock
    private PrReviewRecordMapper prReviewRecordMapper;
    @Mock
    private TransactionTemplate transactionTemplate;
    @Mock
    private TaskEventService taskEventService;
    @Mock
    private JobQueueWakeupPublisher wakeupPublisher;

    @BeforeAll
    static void initMyBatisPlusCache() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, IndexJob.class);
        TableInfoHelper.initTableInfo(assistant, RepoProject.class);
        TableInfoHelper.initTableInfo(assistant, PrReviewRecord.class);
    }

    @Test
    void shouldRequeueRetryableExpiredLeaseAndFailExhaustedLeaseWithRepoRestore() {
        CodePulseProperties props = new CodePulseProperties();
        props.getQueue().setMaxAttempts(2);
        props.getRecovery().setStaleMinutes(15);

        StaleJobRecoveryScheduler scheduler = new StaleJobRecoveryScheduler(
                props, indexJobMapper, repoProjectMapper, prReviewRecordMapper,
                transactionTemplate, taskEventService, wakeupPublisher
        );

        IndexJob retryableJob = IndexJob.builder()
                .jobId("job-requeue-1")
                .repoId(1L)
                .commitSha("sha-1")
                .activateVersion(true)
                .fenceToken(1L)
                .attemptCount(1)
                .stage(IndexJobStage.EMBEDDING.name())
                .build();
        IndexJob exhaustedActivatingJob = IndexJob.builder()
                .jobId("job-exhausted-2")
                .repoId(2L)
                .commitSha("sha-2")
                .activateVersion(true)
                .fenceToken(2L)
                .attemptCount(2)
                .stage(IndexJobStage.EMBEDDING.name())
                .build();
        IndexJob exhaustedAuxJob = IndexJob.builder()
                .jobId("job-aux-exhausted-3")
                .repoId(3L)
                .commitSha("sha-3")
                .activateVersion(false)
                .fenceToken(2L)
                .attemptCount(2)
                .stage(IndexJobStage.CLONING.name())
                .build();

        when(indexJobMapper.selectExpiredLeaseJobs(anyInt()))
                .thenReturn(List.of(retryableJob, exhaustedActivatingJob, exhaustedAuxJob));
        when(indexJobMapper.selectStaleQueuedJobs(eq(15), anyInt())).thenReturn(List.of());
        when(indexJobMapper.requeueExpiredJobWithFence(eq("job-requeue-1"), eq(1L), anyString())).thenReturn(1);
        when(indexJobMapper.failExpiredOrStaleJobWithFence(eq("job-exhausted-2"), eq(2L), anyString())).thenReturn(1);
        when(indexJobMapper.failExpiredOrStaleJobWithFence(eq("job-aux-exhausted-3"), eq(2L), anyString())).thenReturn(1);
        when(indexJobMapper.countOtherActiveActivatingJobs(2L, "job-exhausted-2")).thenReturn(0L);

        when(repoProjectMapper.selectById(1L)).thenReturn(RepoProject.builder().id(1L).repoKey("owner/r1").build());
        when(repoProjectMapper.selectById(2L)).thenReturn(RepoProject.builder().id(2L).repoKey("owner/r2").build());
        when(repoProjectMapper.selectById(3L)).thenReturn(RepoProject.builder().id(3L).repoKey("owner/r3").build());
        when(repoProjectMapper.selectByIdForUpdate(2L)).thenReturn(RepoProject.builder()
                .id(2L).repoKey("owner/r2").activeCommitSha("sha-old").status(RepoStatus.INDEXING.name()).build());

        stubTransactionExecute();

        int processed = scheduler.recoverStaleIndexJobs();
        assertThat(processed).isEqualTo(3);

        // 1. 重入队任务触发唤醒广播
        verify(wakeupPublisher).notifyIndexQueued();
        // 2. activate_version=1 耗尽重试会恢复仓库状态；activate_version=0 绝不锁/改 repo 3
        verify(repoProjectMapper).selectByIdForUpdate(2L);
        verify(repoProjectMapper, never()).selectByIdForUpdate(3L);
        verify(repoProjectMapper).update(any(), any());

        // 3. 验证 PR 审查租约过期重入队与耗尽失败
        PrReviewRecord retryablePr = PrReviewRecord.builder()
                .reviewId("prrev-requeue-1")
                .repoId(1L)
                .repoKey("owner/r1")
                .fenceToken(1L)
                .attemptCount(1)
                .status("REVIEWING")
                .build();
        PrReviewRecord exhaustedPr = PrReviewRecord.builder()
                .reviewId("prrev-fail-2")
                .repoId(1L)
                .repoKey("owner/r1")
                .fenceToken(2L)
                .attemptCount(2)
                .status("REVIEWING")
                .build();
        when(prReviewRecordMapper.selectExpiredLeaseReviews(anyInt())).thenReturn(List.of(retryablePr, exhaustedPr));
        when(prReviewRecordMapper.selectStaleQueuedReviews(eq(15), anyInt())).thenReturn(List.of());
        when(prReviewRecordMapper.requeueExpiredReviewWithFence(eq("prrev-requeue-1"), eq(1L), anyString())).thenReturn(1);
        when(prReviewRecordMapper.failExpiredOrStaleReviewWithFence(eq("prrev-fail-2"), eq(2L), anyString())).thenReturn(1);

        assertThat(scheduler.recoverStalePrReviews()).isEqualTo(2);
        verify(wakeupPublisher).notifyPrReviewQueued();

        ArgumentCaptor<IndexJobEvent> eventCaptor = ArgumentCaptor.forClass(IndexJobEvent.class);
        verify(taskEventService, org.mockito.Mockito.times(5)).publish(eventCaptor.capture());
        assertThat(eventCaptor.getAllValues().get(0).getStage()).isEqualTo("QUEUED");
        assertThat(eventCaptor.getAllValues().get(1).getStage()).isEqualTo("FAILED");
    }

    @Test
    void shouldIsolateLlmAndEmbeddingPermitsAndReleaseIdempotently() {
        CodePulseProperties props = new CodePulseProperties();
        props.getConcurrency().setLlmMaxConcurrent(1);
        props.getConcurrency().setLlmAcquireTimeoutSeconds(1L);
        props.getConcurrency().setEmbeddingMaxConcurrent(1);
        props.getConcurrency().setEmbeddingAcquireTimeoutSeconds(1L);

        AiConcurrencyGuard guard = new AiConcurrencyGuard(props);

        AiConcurrencyGuard.Permit llmPermit = guard.acquireLlmPermit();
        assertThat(guard.availableLlmPermits()).isEqualTo(0);
        assertThat(guard.availableEmbeddingPermits()).isEqualTo(1);

        AiConcurrencyGuard.Permit embPermit = guard.acquireEmbeddingPermit();
        assertThat(guard.availableEmbeddingPermits()).isEqualTo(0);

        assertThatThrownBy(guard::acquireLlmPermit)
                .isInstanceOf(BusinessException.class)
                .extracting("code")
                .isEqualTo(429);

        llmPermit.close();
        llmPermit.close();
        embPermit.close();
        embPermit.close();
        assertThat(guard.availableLlmPermits()).isEqualTo(1);
        assertThat(guard.availableEmbeddingPermits()).isEqualTo(1);
    }

    @Test
    void shouldHashAndVerifyPasswordsWithRandomSalt() {
        PasswordHasher hasher = new PasswordHasher();
        String hash1 = hasher.hash("S3curePass!2026");
        String hash2 = hasher.hash("S3curePass!2026");

        assertThat(hash1).isNotEqualTo(hash2);
        assertThat(hash1).doesNotContain("S3curePass!2026");
        assertThat(hasher.matches("S3curePass!2026", hash1)).isTrue();
        assertThat(hasher.matches("S3curePass!2026", hash2)).isTrue();
        assertThat(hasher.matches("WrongPass", hash1)).isFalse();
        assertThat(hasher.matches("S3curePass!2026", "corrupted-hash")).isFalse();
    }

    @SuppressWarnings("unchecked")
    private void stubTransactionExecute() {
        when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> cb = invocation.getArgument(0);
            return cb.doInTransaction(null);
        });
    }
}

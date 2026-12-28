package com.codepulse.service.recovery;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.codepulse.config.CodePulseProperties;
import com.codepulse.dto.IndexJobEvent;
import com.codepulse.entity.IndexJob;
import com.codepulse.entity.PrReviewRecord;
import com.codepulse.entity.RepoProject;
import com.codepulse.enums.IndexJobStage;
import com.codepulse.enums.RepoStatus;
import com.codepulse.mapper.IndexJobMapper;
import com.codepulse.mapper.PrReviewRecordMapper;
import com.codepulse.mapper.RepoProjectMapper;
import com.codepulse.service.event.TaskEventService;
import com.codepulse.service.queue.JobQueueWakeupPublisher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 基于 MySQL 租约过期与 Fencing Token CAS 的僵死任务巡检与崩溃故障转移调度器（零 Redisson 依赖）。
 * <p>
 * 巡检策略：
 * <ul>
 *     <li>租约过期任务（{@code lease_until IS NULL OR lease_until < NOW()}）：
 *         未超 {@code maxAttempts} 时 CAS 刷新 {@code queued_at = NOW()} 放回队列并广播唤醒（60-90 秒级自动故障转移）；
 *         超过上限则 CAS 收口为 {@code FAILED}，同时递增 {@code fence_token} 封堵晚归僵尸 Worker；</li>
 *     <li>长期滞留 {@code QUEUED} 任务（严格按 {@code queued_at} 判定，避免重入队任务被误杀）：CAS 标 {@code FAILED}；</li>
 *     <li>{@code activate_version = 0} 的辅助索引任务回收失败时绝不修改 {@code cp_repo_project} 状态。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StaleJobRecoveryScheduler {

    private static final int BATCH_SCAN_LIMIT = 50;
    private static final String REQUEUE_REASON = "原执行节点租约已过期（疑似宕机或失联），已自动重新入队交由存活节点接管...";
    private static final String EXHAUSTED_REASON = "任务执行租约过期且已达最大重试次数，系统已自动收敛为失败，请重新提交";
    private static final String STALE_QUEUED_REASON = "任务排队超时仍未被消费，系统巡检已自动回收，请重新提交";

    private final CodePulseProperties properties;
    private final IndexJobMapper indexJobMapper;
    private final RepoProjectMapper repoProjectMapper;
    private final PrReviewRecordMapper prReviewRecordMapper;
    private final TransactionTemplate transactionTemplate;
    private final TaskEventService taskEventService;
    private final JobQueueWakeupPublisher wakeupPublisher;

    /**
     * 定时触发租约过期与僵死排队任务巡检（默认每 30 秒执行一次）。
     */
    @Scheduled(fixedDelayString = "${codepulse.recovery.fixed-delay-ms:30000}", initialDelay = 30_000L)
    public void scheduledRecover() {
        if (!properties.getRecovery().isEnabled()) {
            return;
        }
        int recoveredIndex = recoverStaleIndexJobs();
        int recoveredPr = recoverStalePrReviews();
        if (recoveredIndex > 0 || recoveredPr > 0) {
            log.warn("租约僵死任务定时巡检完成：处理索引任务 {} 个，处理 PR 审查任务 {} 个", recoveredIndex, recoveredPr);
        }
    }

    /**
     * 巡检并处理租约过期或长期滞留排队的仓库索引任务。
     *
     * @return 本轮成功处理（重入队或收敛失败）的任务数
     */
    public int recoverStaleIndexJobs() {
        int maxAttempts = Math.max(1, properties.getQueue().getMaxAttempts());
        int staleMinutes = Math.max(1, properties.getRecovery().getStaleMinutes());
        int processed = 0;
        boolean anyRequeued = false;

        // 1. 处理租约过期的执行中任务（命中 idx_cp_index_job_lease）
        List<IndexJob> expiredJobs = indexJobMapper.selectExpiredLeaseJobs(BATCH_SCAN_LIMIT);
        if (expiredJobs != null) {
            for (IndexJob job : expiredJobs) {
                long fenceToken = job.getFenceToken() == null ? 0L : job.getFenceToken();
                int attempts = job.getAttemptCount() == null ? 0 : job.getAttemptCount();
                if (attempts < maxAttempts) {
                    int rows = indexJobMapper.requeueExpiredJobWithFence(job.getJobId(), fenceToken, REQUEUE_REASON);
                    if (rows > 0) {
                        processed++;
                        anyRequeued = true;
                        RepoProject repo = job.getRepoId() != null ? repoProjectMapper.selectById(job.getRepoId()) : null;
                        taskEventService.publish(IndexJobEvent.builder()
                                .jobId(job.getJobId())
                                .repoId(job.getRepoId())
                                .repoKey(repo != null ? repo.getRepoKey() : "")
                                .commitSha(job.getCommitSha() == null ? "" : job.getCommitSha())
                                .stage(IndexJobStage.QUEUED.name())
                                .progress(5)
                                .message(REQUEUE_REASON)
                                .timestamp(OffsetDateTime.now().toString())
                                .build());
                    }
                } else {
                    if (failIndexJobAndMaybeRestoreRepo(job, fenceToken, EXHAUSTED_REASON)) {
                        processed++;
                    }
                }
            }
        }

        // 2. 兜底处理长期滞留未消费的 QUEUED 任务（按 queued_at 判定）
        List<IndexJob> staleQueued = indexJobMapper.selectStaleQueuedJobs(staleMinutes, BATCH_SCAN_LIMIT);
        if (staleQueued != null) {
            for (IndexJob job : staleQueued) {
                long fenceToken = job.getFenceToken() == null ? 0L : job.getFenceToken();
                if (failIndexJobAndMaybeRestoreRepo(job, fenceToken, STALE_QUEUED_REASON)) {
                    processed++;
                }
            }
        }

        if (anyRequeued) {
            wakeupPublisher.notifyIndexQueued();
        }
        return processed;
    }

    /**
     * 巡检并处理租约过期或长期滞留排队的 PR 审查任务。
     *
     * @return 本轮成功处理的任务数
     */
    public int recoverStalePrReviews() {
        int maxAttempts = Math.max(1, properties.getQueue().getMaxAttempts());
        int staleMinutes = Math.max(1, properties.getRecovery().getStaleMinutes());
        int processed = 0;
        boolean anyRequeued = false;

        // 1. 处理租约过期的执行中审查任务
        List<PrReviewRecord> expiredReviews = prReviewRecordMapper.selectExpiredLeaseReviews(BATCH_SCAN_LIMIT);
        if (expiredReviews != null) {
            for (PrReviewRecord record : expiredReviews) {
                long fenceToken = record.getFenceToken() == null ? 0L : record.getFenceToken();
                int attempts = record.getAttemptCount() == null ? 0 : record.getAttemptCount();
                if (attempts < maxAttempts) {
                    int rows = prReviewRecordMapper.requeueExpiredReviewWithFence(
                            record.getReviewId(), fenceToken, REQUEUE_REASON);
                    if (rows > 0) {
                        processed++;
                        anyRequeued = true;
                        taskEventService.publish(IndexJobEvent.builder()
                                .jobId(record.getReviewId())
                                .repoId(record.getRepoId())
                                .repoKey(record.getRepoKey())
                                .commitSha(record.getIndexedCommitSha() == null ? "" : record.getIndexedCommitSha())
                                .stage("QUEUED")
                                .progress(5)
                                .message(REQUEUE_REASON)
                                .timestamp(OffsetDateTime.now().toString())
                                .build());
                    }
                } else {
                    int rows = prReviewRecordMapper.failExpiredOrStaleReviewWithFence(
                            record.getReviewId(), fenceToken, EXHAUSTED_REASON);
                    if (rows > 0) {
                        processed++;
                        publishFailedPrEvent(record, EXHAUSTED_REASON);
                    }
                }
            }
        }

        // 2. 兜底处理长期滞留未消费的 QUEUED PR 审查任务（按 queued_at 判定）
        List<PrReviewRecord> staleQueued = prReviewRecordMapper.selectStaleQueuedReviews(staleMinutes, BATCH_SCAN_LIMIT);
        if (staleQueued != null) {
            for (PrReviewRecord record : staleQueued) {
                long fenceToken = record.getFenceToken() == null ? 0L : record.getFenceToken();
                int rows = prReviewRecordMapper.failExpiredOrStaleReviewWithFence(
                        record.getReviewId(), fenceToken, STALE_QUEUED_REASON);
                if (rows > 0) {
                    processed++;
                    publishFailedPrEvent(record, STALE_QUEUED_REASON);
                }
            }
        }

        if (anyRequeued) {
            wakeupPublisher.notifyPrReviewQueued();
        }
        return processed;
    }

    private boolean failIndexJobAndMaybeRestoreRepo(IndexJob job, long fenceToken, String reason) {
        RepoProject repo = job.getRepoId() != null ? repoProjectMapper.selectById(job.getRepoId()) : null;
        Boolean updated = transactionTemplate.execute(status -> {
            int rows = indexJobMapper.failExpiredOrStaleJobWithFence(job.getJobId(), fenceToken, reason);
            if (rows <= 0) {
                return false;
            }
            boolean shouldTouchRepo = job.getActivateVersion() == null || job.getActivateVersion();
            if (shouldTouchRepo && job.getRepoId() != null) {
                RepoProject lockedRepo = repoProjectMapper.selectByIdForUpdate(job.getRepoId());
                if (lockedRepo != null
                        && RepoStatus.INDEXING.name().equals(lockedRepo.getStatus())
                        && indexJobMapper.countOtherActiveActivatingJobs(lockedRepo.getId(), job.getJobId()) == 0) {
                    String fallbackStatus = (lockedRepo.getActiveCommitSha() != null && !lockedRepo.getActiveCommitSha().isBlank())
                            ? RepoStatus.READY.name()
                            : RepoStatus.FAILED.name();
                    repoProjectMapper.update(null, new LambdaUpdateWrapper<RepoProject>()
                            .eq(RepoProject::getId, lockedRepo.getId())
                            .set(RepoProject::getStatus, fallbackStatus)
                            .set(RepoProject::getLastError, reason));
                }
            }
            return true;
        });

        if (Boolean.TRUE.equals(updated)) {
            taskEventService.publish(IndexJobEvent.builder()
                    .jobId(job.getJobId())
                    .repoId(job.getRepoId())
                    .repoKey(repo != null ? repo.getRepoKey() : "")
                    .commitSha(job.getCommitSha() == null ? "" : job.getCommitSha())
                    .stage(IndexJobStage.FAILED.name())
                    .progress(100)
                    .message(reason)
                    .timestamp(OffsetDateTime.now().toString())
                    .build());
            return true;
        }
        return false;
    }

    private void publishFailedPrEvent(PrReviewRecord record, String reason) {
        taskEventService.publish(IndexJobEvent.builder()
                .jobId(record.getReviewId())
                .repoId(record.getRepoId())
                .repoKey(record.getRepoKey())
                .commitSha(record.getIndexedCommitSha() == null ? "" : record.getIndexedCommitSha())
                .stage("FAILED")
                .progress(100)
                .message(reason)
                .timestamp(OffsetDateTime.now().toString())
                .build());
    }
}

package com.codepulse.service.queue;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.codepulse.config.CodePulseProperties;
import com.codepulse.dto.IndexJobEvent;
import com.codepulse.entity.IndexJob;
import com.codepulse.entity.RepoProject;
import com.codepulse.enums.IndexJobStage;
import com.codepulse.enums.RepoStatus;
import com.codepulse.mapper.IndexJobMapper;
import com.codepulse.mapper.PrReviewRecordMapper;
import com.codepulse.mapper.RepoProjectMapper;
import com.codepulse.service.event.TaskEventService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 持久化任务租约心跳续期、硬超时确定性收口与优雅停机无损回队管理器（替代 Redisson Watchdog）。
 * <p>
 * 核心机制：
 * <ul>
 *     <li>活跃任务定期续约（默认每 15s 续至 {@code NOW() + 60s}），续约 SQL 强制校验 {@code worker_id + fence_token}；</li>
 *     <li>单任务设置最长执行硬上限（索引默认 600s、PR 审查默认 960s）：超期直接确定性 CAS 置为 {@code FAILED}、递增 {@code fence_token}
 *         并中断工作线程，杜绝挂死任务被无限续租或与回收器竞态；</li>
 *     <li>停机时由调度器在等待在途 Worker 超时后调用 {@link #releaseAllRemainingOnShutdown()}，先无损放回队列（不消耗 {@code attempt_count}）
 *         再关闭心跳线程，保证发版重启绝不误杀长任务。</li>
 * </ul>
 */
@Slf4j
@Service
public class JobLeaseHeartbeatManager {

    private final IndexJobMapper indexJobMapper;
    private final PrReviewRecordMapper prReviewRecordMapper;
    private final RepoProjectMapper repoProjectMapper;
    private final TransactionTemplate transactionTemplate;
    private final TaskEventService taskEventService;
    private final JobQueueWakeupPublisher wakeupPublisher;
    private final CodePulseProperties properties;

    private final ConcurrentHashMap<String, LeaseHandle> activeLeases = new ConcurrentHashMap<>();
    private final ScheduledExecutorService heartbeatScheduler;
    private final AtomicBoolean schedulerStopped = new AtomicBoolean(false);

    public JobLeaseHeartbeatManager(IndexJobMapper indexJobMapper,
                                    PrReviewRecordMapper prReviewRecordMapper,
                                    RepoProjectMapper repoProjectMapper,
                                    TransactionTemplate transactionTemplate,
                                    TaskEventService taskEventService,
                                    JobQueueWakeupPublisher wakeupPublisher,
                                    CodePulseProperties properties) {
        this.indexJobMapper = indexJobMapper;
        this.prReviewRecordMapper = prReviewRecordMapper;
        this.repoProjectMapper = repoProjectMapper;
        this.transactionTemplate = transactionTemplate;
        this.taskEventService = taskEventService;
        this.wakeupPublisher = wakeupPublisher;
        this.properties = properties;

        this.heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cp-lease-heartbeat");
            t.setDaemon(true);
            return t;
        });
        long intervalMs = Math.max(2_000L, properties.getQueue().getHeartbeatIntervalMs());
        this.heartbeatScheduler.scheduleWithFixedDelay(this::tickAllLeasesSafely, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    /**
     * 为当前正在执行的仓库索引任务注册租约心跳与硬超时监控。
     */
    public LeaseHandle registerIndexLease(String jobId,
                                          Long repoId,
                                          String repoKey,
                                          String commitSha,
                                          String workerId,
                                          long fenceToken,
                                          Thread workerThread) {
        long maxSec = Math.max(60L, properties.getQueue().getIndexMaxExecutionSeconds());
        return registerLease(JobType.INDEX, jobId, repoId, repoKey, commitSha, workerId, fenceToken, workerThread, Duration.ofSeconds(maxSec));
    }

    /**
     * 为当前正在执行的 PR 审查任务注册租约心跳与硬超时监控。
     */
    public LeaseHandle registerPrReviewLease(String reviewId,
                                             Long repoId,
                                             String repoKey,
                                             String commitSha,
                                             String workerId,
                                             long fenceToken,
                                             Thread workerThread) {
        long maxSec = Math.max(120L, properties.getQueue().getPrReviewMaxExecutionSeconds());
        return registerLease(JobType.PR_REVIEW, reviewId, repoId, repoKey, commitSha, workerId, fenceToken, workerThread, Duration.ofSeconds(maxSec));
    }

    /**
     * 注销已结束任务的租约心跳。
     */
    public void unregister(LeaseHandle handle) {
        if (handle == null) {
            return;
        }
        activeLeases.remove(handle.registryKey(), handle);
    }

    /**
     * 在优雅停机等待宽限期结束后调用：将本节点尚未完结的在途任务无损放回队列（不扣 {@code attempt_count}），
     * 广播唤醒并中断工作线程，最后关闭心跳调度器。
     */
    public void releaseAllRemainingOnShutdown() {
        for (Map.Entry<String, LeaseHandle> entry : activeLeases.entrySet()) {
            LeaseHandle lease = entry.getValue();
            if (!activeLeases.remove(entry.getKey(), lease)) {
                continue;
            }
            lease.markLost(false);
            try {
                if (lease.jobType() == JobType.INDEX) {
                    int rows = indexJobMapper.requeueOnShutdownWithFence(
                            lease.bizId(), lease.workerId(), lease.fenceToken(),
                            "节点优雅停机，任务已无损放回队列等待存活节点接管...");
                    if (rows > 0) {
                        log.info("停机已无损放回在途索引任务至队列（不扣重试次数）: jobId={}", lease.bizId());
                        wakeupPublisher.notifyIndexQueued();
                    }
                } else {
                    int rows = prReviewRecordMapper.requeueOnShutdownWithFence(
                            lease.bizId(), lease.workerId(), lease.fenceToken(),
                            "节点优雅停机，审查任务已无损放回队列等待存活节点接管...");
                    if (rows > 0) {
                        log.info("停机已无损放回在途 PR 审查任务至队列（不扣重试次数）: reviewId={}", lease.bizId());
                        wakeupPublisher.notifyPrReviewQueued();
                    }
                }
            } catch (Exception ex) {
                log.warn("停机无损放回任务失败（租约过期后巡检将接管）: type={}, bizId={}, reason={}",
                        lease.jobType(), lease.bizId(), ex.getMessage());
            } finally {
                if (lease.workerThread() != null) {
                    lease.workerThread().interrupt();
                }
            }
        }
        shutdownScheduler();
    }

    /**
     * 仅关闭心跳线程池（供无残留任务的正常停机或单测收尾使用）。
     */
    public void shutdownScheduler() {
        if (schedulerStopped.compareAndSet(false, true)) {
            heartbeatScheduler.shutdownNow();
        }
    }

    /**
     * 立即执行一轮全量租约检查（包级/公开可见便于单元测试直接触发验证）。
     */
    public void tickAllLeasesSafely() {
        if (activeLeases.isEmpty()) {
            return;
        }
        Instant now = Instant.now();
        int leaseSeconds = Math.max(15, properties.getQueue().getLeaseSeconds());

        for (Map.Entry<String, LeaseHandle> entry : activeLeases.entrySet()) {
            LeaseHandle lease = entry.getValue();
            try {
                if (now.isAfter(lease.maxExecutionDeadline())) {
                    handleHardTimeout(entry.getKey(), lease);
                    continue;
                }
                int renewed = (lease.jobType() == JobType.INDEX)
                        ? indexJobMapper.renewLease(lease.bizId(), lease.workerId(), lease.fenceToken(), leaseSeconds)
                        : prReviewRecordMapper.renewLease(lease.bizId(), lease.workerId(), lease.fenceToken(), leaseSeconds);
                if (renewed <= 0) {
                    if (activeLeases.remove(entry.getKey(), lease)) {
                        lease.markLost(false);
                        log.warn("任务租约续期返回 0 行（疑似已被回收或围栏令牌失效），立即通知中断: type={}, bizId={}, fence={}",
                                lease.jobType(), lease.bizId(), lease.fenceToken());
                        if (lease.workerThread() != null) {
                            lease.workerThread().interrupt();
                        }
                    }
                }
            } catch (Exception ex) {
                log.warn("执行任务租约心跳异常（将在下一周期重试）: type={}, bizId={}, reason={}",
                        lease.jobType(), lease.bizId(), ex.getMessage());
            }
        }
    }

    private void handleHardTimeout(String key, LeaseHandle lease) {
        if (!activeLeases.remove(key, lease)) {
            return;
        }
        lease.markLost(true);
        long maxSec = lease.maxExecutionSeconds();
        String timeoutMsg = "任务执行超过最大允许时长（" + maxSec + "s），系统已强制超时终止，请检查目标仓库规模或网络状态后重试";
        log.error("任务触发硬超时上限，正在确定性 CAS 收口为 FAILED 并中断工作线程: type={}, bizId={}, fence={}, maxSec={}s",
                lease.jobType(), lease.bizId(), lease.fenceToken(), maxSec);

        boolean markedFailed = false;
        try {
            if (lease.jobType() == JobType.INDEX) {
                markedFailed = Boolean.TRUE.equals(transactionTemplate.execute(status -> {
                    IndexJob lockedJob = indexJobMapper.selectByJobIdForUpdate(lease.bizId());
                    int rows = indexJobMapper.markTimedOutWithFence(
                            lease.bizId(), lease.workerId(), lease.fenceToken(), timeoutMsg);
                    if (rows > 0 && lockedJob != null && Boolean.TRUE.equals(lockedJob.getActivateVersion())
                            && lockedJob.getRepoId() != null) {
                        restoreRepoStatusIfNeeded(lockedJob.getRepoId(), lease.bizId(), timeoutMsg);
                    }
                    return rows > 0;
                }));
            } else {
                int rows = prReviewRecordMapper.markTimedOutWithFence(
                        lease.bizId(), lease.workerId(), lease.fenceToken(), timeoutMsg);
                markedFailed = rows > 0;
            }
        } catch (Exception ex) {
            log.error("硬超时确定性 CAS 标 FAILED 异常: type={}, bizId={}, reason={}",
                    lease.jobType(), lease.bizId(), ex.getMessage());
        }

        if (markedFailed) {
            taskEventService.publish(IndexJobEvent.builder()
                    .jobId(lease.bizId())
                    .repoId(lease.repoId())
                    .repoKey(lease.repoKey() == null ? "" : lease.repoKey())
                    .commitSha(lease.commitSha() == null ? "" : lease.commitSha())
                    .stage(IndexJobStage.FAILED.name())
                    .progress(100)
                    .message(timeoutMsg)
                    .timestamp(OffsetDateTime.now().toString())
                    .build());
        }

        if (lease.workerThread() != null) {
            lease.workerThread().interrupt();
        }
    }

    private void restoreRepoStatusIfNeeded(Long repoId, String excludeJobId, String errorMsg) {
        RepoProject repo = repoProjectMapper.selectByIdForUpdate(repoId);
        if (repo == null || !RepoStatus.INDEXING.name().equals(repo.getStatus())) {
            return;
        }
        if (indexJobMapper.countOtherActiveActivatingJobs(repoId, excludeJobId) > 0) {
            return;
        }
        String fallbackStatus = (repo.getActiveCommitSha() != null && !repo.getActiveCommitSha().isBlank())
                ? RepoStatus.READY.name()
                : RepoStatus.FAILED.name();
        repoProjectMapper.update(null, new LambdaUpdateWrapper<RepoProject>()
                .eq(RepoProject::getId, repoId)
                .set(RepoProject::getStatus, fallbackStatus)
                .set(RepoProject::getLastError, errorMsg));
    }

    private LeaseHandle registerLease(JobType jobType,
                                      String bizId,
                                      Long repoId,
                                      String repoKey,
                                      String commitSha,
                                      String workerId,
                                      long fenceToken,
                                      Thread workerThread,
                                      Duration maxDuration) {
        LeaseHandle handle = new LeaseHandle(
                jobType,
                bizId,
                repoId,
                repoKey,
                commitSha,
                workerId,
                fenceToken,
                workerThread,
                Instant.now().plus(maxDuration),
                maxDuration.toSeconds()
        );
        activeLeases.put(handle.registryKey(), handle);
        return handle;
    }

    public int getActiveLeaseCount() {
        return activeLeases.size();
    }

    /**
     * 租约类型枚举。
     */
    public enum JobType {
        INDEX,
        PR_REVIEW
    }

    /**
     * 当前活跃任务租约句柄。
     */
    public static final class LeaseHandle {
        private final JobType jobType;
        private final String bizId;
        private final Long repoId;
        private final String repoKey;
        private final String commitSha;
        private final String workerId;
        private final long fenceToken;
        private final Thread workerThread;
        private final Instant maxExecutionDeadline;
        private final long maxExecutionSeconds;
        private final AtomicBoolean lost = new AtomicBoolean(false);
        private final AtomicBoolean timedOut = new AtomicBoolean(false);

        LeaseHandle(JobType jobType,
                    String bizId,
                    Long repoId,
                    String repoKey,
                    String commitSha,
                    String workerId,
                    long fenceToken,
                    Thread workerThread,
                    Instant maxExecutionDeadline,
                    long maxExecutionSeconds) {
            this.jobType = jobType;
            this.bizId = bizId;
            this.repoId = repoId;
            this.repoKey = repoKey;
            this.commitSha = commitSha;
            this.workerId = workerId;
            this.fenceToken = fenceToken;
            this.workerThread = workerThread;
            this.maxExecutionDeadline = maxExecutionDeadline;
            this.maxExecutionSeconds = maxExecutionSeconds;
        }

        public String registryKey() {
            return jobType.name() + ":" + bizId;
        }

        public JobType jobType() {
            return jobType;
        }

        public String bizId() {
            return bizId;
        }

        public Long repoId() {
            return repoId;
        }

        public String repoKey() {
            return repoKey;
        }

        public String commitSha() {
            return commitSha;
        }

        public String workerId() {
            return workerId;
        }

        public long fenceToken() {
            return fenceToken;
        }

        public Thread workerThread() {
            return workerThread;
        }

        public Instant maxExecutionDeadline() {
            return maxExecutionDeadline;
        }

        public long maxExecutionSeconds() {
            return maxExecutionSeconds;
        }

        public boolean isLost() {
            return lost.get();
        }

        public boolean isTimedOut() {
            return timedOut.get();
        }

        void markLost(boolean isTimeout) {
            if (isTimeout) {
                timedOut.set(true);
            }
            lost.set(true);
        }

        /**
         * 供业务管道在每个阶段入口做快速健康检查，一旦租约失效或硬超时立即中断执行。
         */
        public void ensureHealthyOrThrow() {
            if (lost.get() || Thread.currentThread().isInterrupted()) {
                throw new StaleFenceTokenException(
                        timedOut.get()
                                ? "任务已触发硬超时终止: " + bizId
                                : "任务租约已失效或线程被中断: " + bizId,
                        timedOut.get());
            }
        }
    }
}

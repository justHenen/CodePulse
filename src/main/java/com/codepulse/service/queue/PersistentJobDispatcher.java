package com.codepulse.service.queue;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.entity.IndexJob;
import com.codepulse.entity.PrReviewRecord;
import com.codepulse.service.index.RepoIndexPipelineService;
import com.codepulse.service.review.PrReviewService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 持久化租约任务队列核心调度器（Redis Pub/Sub 毫秒级唤醒 + 2 秒兜底轮询 + 严格槽位背压 + 有序优雅停机）。
 * <p>
 * 停机生命周期顺序（通过 {@link SmartLifecycle} 严格保障）：
 * <ol>
 *     <li>立即停止新任务抢占与唤醒响应；</li>
 *     <li>在<strong>保持心跳线程存活</strong>的前提下，等待两个 Worker 池的在途任务收尾（默认最多 30 秒）；</li>
 *     <li>若宽限期结束后仍有在途任务未完结，调用 {@link JobLeaseHeartbeatManager#releaseAllRemainingOnShutdown()}
 *         将其无损放回队列（不消耗 {@code attempt_count}）并广播唤醒，随后再关闭心跳线程。</li>
 * </ol>
 */
@Slf4j
@Component
public class PersistentJobDispatcher implements MessageListener, SmartLifecycle {

    private final PersistentJobQueueService jobQueueService;
    private final JobLeaseHeartbeatManager heartbeatManager;
    private final RepoIndexPipelineService repoIndexPipelineService;
    private final PrReviewService prReviewService;
    private final ThreadPoolTaskExecutor repoIndexWorkerExecutor;
    private final ThreadPoolTaskExecutor prReviewWorkerExecutor;
    private final CodePulseProperties properties;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private final AtomicInteger activeIndexWorkers = new AtomicInteger(0);
    private final AtomicInteger activePrWorkers = new AtomicInteger(0);

    public PersistentJobDispatcher(PersistentJobQueueService jobQueueService,
                                   JobLeaseHeartbeatManager heartbeatManager,
                                   RepoIndexPipelineService repoIndexPipelineService,
                                   PrReviewService prReviewService,
                                   @Qualifier("repoIndexWorkerExecutor") ThreadPoolTaskExecutor repoIndexWorkerExecutor,
                                   @Qualifier("prReviewWorkerExecutor") ThreadPoolTaskExecutor prReviewWorkerExecutor,
                                   CodePulseProperties properties) {
        this.jobQueueService = jobQueueService;
        this.heartbeatManager = heartbeatManager;
        this.repoIndexPipelineService = repoIndexPipelineService;
        this.prReviewWorkerExecutor = prReviewWorkerExecutor;
        this.prReviewService = prReviewService;
        this.repoIndexWorkerExecutor = repoIndexWorkerExecutor;
        this.properties = properties;
    }

    /**
     * 接收 Redis Pub/Sub 轻量唤醒信号并立即触发对应通道抢占。
     */
    @Override
    public void onMessage(Message message, byte[] pattern) {
        if (!isDispatchable() || message == null || message.getBody() == null) {
            return;
        }
        String signal = new String(message.getBody(), StandardCharsets.UTF_8).trim();
        if (JobQueueWakeupPublisher.SIGNAL_INDEX.equals(signal)) {
            dispatchIndexJobs();
        } else if (JobQueueWakeupPublisher.SIGNAL_PR_REVIEW.equals(signal)) {
            dispatchPrReviews();
        } else {
            dispatchIndexJobs();
            dispatchPrReviews();
        }
    }

    /**
     * 后台 2 秒兜底轮询扫描（防止 Redis 瞬断或重启期间丢失 Pub/Sub 唤醒信号）。
     */
    @Scheduled(fixedDelayString = "${codepulse.queue.poll-interval-ms:2000}", initialDelay = 1_500L)
    public void pollFallback() {
        if (!isDispatchable()) {
            return;
        }
        dispatchIndexJobs();
        dispatchPrReviews();
    }

    /**
     * 按仓库索引通道剩余并发槽位尽可能抢占并异步执行任务（先占槽位再抢 DB 租约，零空占）。
     */
    public void dispatchIndexJobs() {
        int maxConcurrency = Math.max(1, properties.getQueue().getIndexConcurrency());
        while (isDispatchable() && tryReserveSlot(activeIndexWorkers, maxConcurrency)) {
            Optional<IndexJob> claimedOpt;
            try {
                claimedOpt = jobQueueService.claimNextIndexJob();
            } catch (Exception ex) {
                activeIndexWorkers.decrementAndGet();
                log.warn("抢占仓库索引任务异常: {}", ex.getMessage());
                return;
            }
            if (claimedOpt.isEmpty()) {
                activeIndexWorkers.decrementAndGet();
                return;
            }
            IndexJob claimed = claimedOpt.get();
            try {
                repoIndexWorkerExecutor.execute(() -> {
                    try {
                        repoIndexPipelineService.executeClaimedJob(claimed);
                    } finally {
                        activeIndexWorkers.decrementAndGet();
                        if (isDispatchable()) {
                            dispatchIndexJobs();
                        }
                    }
                });
            } catch (RejectedExecutionException ex) {
                activeIndexWorkers.decrementAndGet();
                log.warn("索引 Worker 池拒绝执行已抢占任务（租约过期后巡检将自动接管）: jobId={}", claimed.getJobId());
                return;
            }
        }
    }

    /**
     * 按 PR 审查通道剩余并发槽位尽可能抢占并异步执行任务。
     */
    public void dispatchPrReviews() {
        int maxConcurrency = Math.max(1, properties.getQueue().getPrReviewConcurrency());
        while (isDispatchable() && tryReserveSlot(activePrWorkers, maxConcurrency)) {
            Optional<PrReviewRecord> claimedOpt;
            try {
                claimedOpt = jobQueueService.claimNextPrReview();
            } catch (Exception ex) {
                activePrWorkers.decrementAndGet();
                log.warn("抢占 PR 审查任务异常: {}", ex.getMessage());
                return;
            }
            if (claimedOpt.isEmpty()) {
                activePrWorkers.decrementAndGet();
                return;
            }
            PrReviewRecord claimed = claimedOpt.get();
            try {
                prReviewWorkerExecutor.execute(() -> {
                    try {
                        prReviewService.executeClaimedReview(claimed);
                    } finally {
                        activePrWorkers.decrementAndGet();
                        if (isDispatchable()) {
                            dispatchPrReviews();
                        }
                    }
                });
            } catch (RejectedExecutionException ex) {
                activePrWorkers.decrementAndGet();
                log.warn("PR Worker 池拒绝执行已抢占任务（租约过期后巡检将自动接管）: reviewId={}", claimed.getReviewId());
                return;
            }
        }
    }

    @Override
    public void start() {
        shuttingDown.set(false);
        running.set(true);
        if (properties.getQueue().isEnabled()) {
            log.info("持久化租约任务调度器已启动: workerId={}, indexConcurrency={}, prConcurrency={}",
                    jobQueueService.getWorkerId(),
                    properties.getQueue().getIndexConcurrency(),
                    properties.getQueue().getPrReviewConcurrency());
        }
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        shuttingDown.set(true);
        long awaitSeconds = Math.max(1L, properties.getQueue().getShutdownAwaitSeconds());
        log.info("持久化租约任务调度器开始有序停机：已停止抢占新任务，等待在途 Worker 收尾（最长 {}s，期间保持租约心跳）...", awaitSeconds);

        try {
            repoIndexWorkerExecutor.getThreadPoolExecutor().shutdown();
            prReviewWorkerExecutor.getThreadPoolExecutor().shutdown();

            long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(awaitSeconds);
            awaitExecutorUntil(repoIndexWorkerExecutor, deadlineNanos);
            awaitExecutorUntil(prReviewWorkerExecutor, deadlineNanos);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("优雅停机等待在途 Worker 时被中断");
        } finally {
            // 在途任务若超时仍未完结，先无损放回队列（不扣 attempt_count）再关闭心跳线程
            heartbeatManager.releaseAllRemainingOnShutdown();
            repoIndexWorkerExecutor.getThreadPoolExecutor().shutdownNow();
            prReviewWorkerExecutor.getThreadPoolExecutor().shutdownNow();
            log.info("持久化租约任务调度器已完成有序停机");
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        // 靠后停止优先级高于数据源/Redis 连接池，确保在途任务与无损回队 SQL 执行时连接仍可用
        return Integer.MAX_VALUE - 100;
    }

    private boolean isDispatchable() {
        return properties.getQueue().isEnabled() && running.get() && !shuttingDown.get();
    }

    private boolean tryReserveSlot(AtomicInteger counter, int max) {
        while (true) {
            int current = counter.get();
            if (current >= max) {
                return false;
            }
            if (counter.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    private void awaitExecutorUntil(ThreadPoolTaskExecutor executor, long deadlineNanos) throws InterruptedException {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            return;
        }
        executor.getThreadPoolExecutor().awaitTermination(remainingNanos, TimeUnit.NANOSECONDS);
    }
}

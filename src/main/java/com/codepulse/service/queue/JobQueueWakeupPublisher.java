package com.codepulse.service.queue;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * 基于 Redis Pub/Sub 的持久化任务队列轻量即时唤醒发布器。
 * <p>
 * 仅在短事务成功提交 {@code QUEUED} 任务后广播轻量信号（{@code INDEX / PR_REVIEW}），
 * 令所有存活节点的 Worker 毫秒级触发抢占；若 Redis 瞬断也不影响可靠性，后台 2 秒兜底轮询会自动接管。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class JobQueueWakeupPublisher {

    /**
     * Redis Pub/Sub 任务队列唤醒频道名称。
     */
    public static final String WAKEUP_CHANNEL = "codepulse:wakeup:job-queue";

    public static final String SIGNAL_INDEX = "INDEX";
    public static final String SIGNAL_PR_REVIEW = "PR_REVIEW";

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 广播仓库索引任务队列即时唤醒信号。
     */
    public void notifyIndexQueued() {
        publishSignal(SIGNAL_INDEX);
    }

    /**
     * 广播 PR 审查任务队列即时唤醒信号。
     */
    public void notifyPrReviewQueued() {
        publishSignal(SIGNAL_PR_REVIEW);
    }

    private void publishSignal(String signal) {
        try {
            stringRedisTemplate.convertAndSend(WAKEUP_CHANNEL, signal);
        } catch (Exception ex) {
            log.debug("广播任务队列 Redis Pub/Sub 唤醒信号失败（将由兜底轮询接管）: signal={}, reason={}",
                    signal, ex.getMessage());
        }
    }
}

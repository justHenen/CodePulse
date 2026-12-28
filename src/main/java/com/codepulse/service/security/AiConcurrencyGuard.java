package com.codepulse.service.security;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 上游 AI 模型并发信号量与双通道资源隔离守卫。
 * <p>
 * 将「在线主推理模型（架构问答 + PR Agent 审查）」与「离线/批量向量化（Embedding）」拆分为两把独立的公平
 * {@link Semaphore}，避免大仓库批量向量化挤占在线问答额度，并控制对上游供应商 RPM/并发限额的瞬时冲击；
 * 许可句柄实现 {@link AutoCloseable} 且内置 {@link AtomicBoolean} 幂等释放，杜绝异常或 SSE 断连场景下的许可泄漏。
 */
@Slf4j
@Component
public class AiConcurrencyGuard {

    private final CodePulseProperties properties;
    private final Semaphore llmSemaphore;
    private final Semaphore embeddingSemaphore;

    /**
     * 构造 AI 并发信号量守卫。
     *
     * @param properties 应用核心配置属性
     */
    public AiConcurrencyGuard(CodePulseProperties properties) {
        this.properties = properties;
        int llmMax = Math.max(1, properties.getConcurrency().getLlmMaxConcurrent());
        int embMax = Math.max(1, properties.getConcurrency().getEmbeddingMaxConcurrent());
        this.llmSemaphore = new Semaphore(llmMax, true);
        this.embeddingSemaphore = new Semaphore(embMax, true);
    }

    /**
     * 申请一个在线大模型推理并发许可（超时抛出 429）。
     *
     * @return 支持幂等释放的许可句柄
     */
    public Permit acquireLlmPermit() {
        long timeoutSec = Math.max(1L, properties.getConcurrency().getLlmAcquireTimeoutSeconds());
        return acquire(llmSemaphore, timeoutSec, "大模型推理");
    }

    /**
     * 申请一个批量 Embedding 向量化并发许可（与在线 LLM 通道物理隔离，超时抛出 429）。
     *
     * @return 支持幂等释放的许可句柄
     */
    public Permit acquireEmbeddingPermit() {
        long timeoutSec = Math.max(1L, properties.getConcurrency().getEmbeddingAcquireTimeoutSeconds());
        return acquire(embeddingSemaphore, timeoutSec, "向量化");
    }

    /**
     * 返回当前在线 LLM 通道剩余可用并发许可数（便于监控与单元测试断言）。
     */
    public int availableLlmPermits() {
        return llmSemaphore.availablePermits();
    }

    /**
     * 返回当前 Embedding 通道剩余可用并发许可数（便于监控与单元测试断言）。
     */
    public int availableEmbeddingPermits() {
        return embeddingSemaphore.availablePermits();
    }

    private Permit acquire(Semaphore semaphore, long timeoutSeconds, String channelLabel) {
        try {
            boolean acquired = semaphore.tryAcquire(timeoutSeconds, TimeUnit.SECONDS);
            if (!acquired) {
                log.warn("上游{}并发通道已满（等待 {}s 超时）", channelLabel, timeoutSeconds);
                throw new BusinessException(429, "当前" + channelLabel + "通道繁忙，排队人数较多，请稍后重试");
            }
            return new Permit(semaphore);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(503, "等待" + channelLabel + "并发许可被中断，请稍后重试");
        }
    }

    /**
     * 支持多次调用安全幂等释放的并发许可句柄。
     */
    public static final class Permit implements AutoCloseable {

        private final Semaphore semaphore;
        private final AtomicBoolean released = new AtomicBoolean(false);

        private Permit(Semaphore semaphore) {
            this.semaphore = semaphore;
        }

        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {
                semaphore.release();
            }
        }
    }
}

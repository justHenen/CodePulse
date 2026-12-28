package com.codepulse.config;

import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 资源物理隔离的异步有界线程池配置。
 * <p>
 * 按任务类型拆分为独立有界线程池，避免不同延迟特征的任务互相拖垮，并切断父子任务共用同一线程池的死锁隐患：
 * <ul>
 *     <li>{@code qaStreamExecutor}：在线流式架构问答主流程；</li>
 *     <li>{@code retrievalKeywordExecutor}：混合检索精确符号/BM25 关键词召回子任务（与 {@code qaStreamExecutor} 物理隔离，消除线程饥饿死锁）；</li>
 *     <li>{@code traceAsyncExecutor}：旁路观测 Trace 异步落库；</li>
 *     <li>{@code repoIndexWorkerExecutor}：MySQL 租约队列仓库 AST 索引消费者专用池；</li>
 *     <li>{@code prReviewWorkerExecutor}：MySQL 租约队列 PR 智能审查消费者专用池。</li>
 * </ul>
 */
@Configuration
@EnableAsync
@RequiredArgsConstructor
public class AsyncConfig {

    private final CodePulseProperties properties;

    /**
     * 在线流式架构问答主任务专用有界线程池。
     */
    @Bean("qaStreamExecutor")
    public Executor qaStreamExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(64);
        executor.setThreadNamePrefix("cp-qa-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(15);
        executor.initialize();
        return executor;
    }

    /**
     * 混合检索精确符号/BM25 关键词召回专用有界线程池。
     * <p>
     * 与 {@code qaStreamExecutor} 物理隔离：当高并发问答占满 {@code qaStreamExecutor} 核心线程且有界队列未满时，
     * 父任务提交到独立子线程池的关键词召回不会被阻塞在父池队尾，彻底避免线程饥饿死锁。
     */
    @Bean("retrievalKeywordExecutor")
    public Executor retrievalKeywordExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(64);
        executor.setThreadNamePrefix("cp-retrieval-kw-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(10);
        executor.initialize();
        return executor;
    }

    /**
     * 旁路异步 Trace 落库专用线程池（与在线问答及离线作业物理隔离）。
     */
    @Bean("traceAsyncExecutor")
    public Executor traceAsyncExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(500);
        executor.setThreadNamePrefix("cp-trace-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.DiscardOldestPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(10);
        executor.initialize();
        return executor;
    }

    /**
     * 持久化租约队列：仓库 AST 索引异步 Worker 专用有界线程池（由 {@code PersistentJobDispatcher} 统一优雅停机编排）。
     */
    @Bean("repoIndexWorkerExecutor")
    public ThreadPoolTaskExecutor repoIndexWorkerExecutor() {
        int concurrency = Math.max(1, properties.getQueue().getIndexConcurrency());
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(concurrency);
        executor.setMaxPoolSize(concurrency);
        executor.setQueueCapacity(concurrency * 2);
        executor.setThreadNamePrefix("cp-index-worker-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.initialize();
        return executor;
    }

    /**
     * 持久化租约队列：PR 智能审查异步 Worker 专用有界线程池（由 {@code PersistentJobDispatcher} 统一优雅停机编排）。
     */
    @Bean("prReviewWorkerExecutor")
    public ThreadPoolTaskExecutor prReviewWorkerExecutor() {
        int concurrency = Math.max(1, properties.getQueue().getPrReviewConcurrency());
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(concurrency);
        executor.setMaxPoolSize(concurrency);
        executor.setQueueCapacity(concurrency * 2);
        executor.setThreadNamePrefix("cp-pr-worker-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.initialize();
        return executor;
    }
}

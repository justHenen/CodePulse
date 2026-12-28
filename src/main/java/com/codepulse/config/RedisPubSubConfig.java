package com.codepulse.config;

import com.codepulse.service.event.TaskEventService;
import com.codepulse.service.queue.JobQueueWakeupPublisher;
import com.codepulse.service.queue.PersistentJobDispatcher;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * Redis Pub/Sub 监听容器配置类。
 * <p>
 * 统一托管两类轻量跨节点广播频道：
 * <ul>
 *     <li>{@link TaskEventService#INDEX_EVENT_CHANNEL}：跨节点 SSE 实时任务进度广播；</li>
 *     <li>{@link JobQueueWakeupPublisher#WAKEUP_CHANNEL}：持久化任务入队即时唤醒信号。</li>
 * </ul>
 */
@Configuration
@RequiredArgsConstructor
public class RedisPubSubConfig {

    private final TaskEventService taskEventService;
    private final PersistentJobDispatcher persistentJobDispatcher;

    @Bean
    public RedisMessageListenerContainer redisMessageListenerContainer(RedisConnectionFactory connectionFactory) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(taskEventService, new ChannelTopic(TaskEventService.INDEX_EVENT_CHANNEL));
        container.addMessageListener(persistentJobDispatcher, new ChannelTopic(JobQueueWakeupPublisher.WAKEUP_CHANNEL));
        return container;
    }
}

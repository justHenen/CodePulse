package com.codepulse.service.event;

import com.codepulse.dto.IndexJobEvent;
import com.codepulse.enums.IndexJobStage;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

/**
 * 基于 Redis Pub/Sub 与 SSE 的实时任务进度服务单元测试。
 */
@ExtendWith(MockitoExtension.class)
class TaskEventServiceTest {

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    private ObjectMapper objectMapper;
    private TaskEventService taskEventService;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        taskEventService = new TaskEventService(stringRedisTemplate, objectMapper);
    }

    @Test
    void shouldPublishToRedisPubSubAndCleanSubscribersOnTerminalEvent() throws Exception {
        String jobId = "job-test001";
        IndexJobEvent initial = IndexJobEvent.builder()
                .jobId(jobId)
                .repoId(1L)
                .repoKey("owner/repo")
                .commitSha("sha1")
                .stage(IndexJobStage.QUEUED.name())
                .progress(5)
                .message("已入队")
                .build();

        SseEmitter emitter = taskEventService.subscribe(jobId, initial);
        assertThat(emitter).isNotNull();
        assertThat(taskEventService.getActiveSubscriberCount(jobId)).isEqualTo(1);

        IndexJobEvent finished = IndexJobEvent.builder()
                .jobId(jobId)
                .repoId(1L)
                .repoKey("owner/repo")
                .commitSha("sha1")
                .stage(IndexJobStage.COMPLETED.name())
                .progress(100)
                .message("索引完成")
                .build();

        taskEventService.publish(finished);

        ArgumentCaptor<String> jsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(stringRedisTemplate).convertAndSend(eq(TaskEventService.INDEX_EVENT_CHANNEL), jsonCaptor.capture());

        // 模拟 Redis Pub/Sub 将同一 JSON 广播回本地监听方法
        byte[] channelBytes = TaskEventService.INDEX_EVENT_CHANNEL.getBytes(StandardCharsets.UTF_8);
        byte[] bodyBytes = jsonCaptor.getValue().getBytes(StandardCharsets.UTF_8);
        taskEventService.onMessage(new DefaultMessage(channelBytes, bodyBytes), channelBytes);

        // 收到终态 COMPLETED 事件后应自动完成并清理订阅者，杜绝内存泄漏
        assertThat(taskEventService.getActiveSubscriberCount(jobId)).isZero();
    }

    @Test
    void shouldFallbackToLocalDispatchWhenRedisPublishFails() {
        String jobId = "job-fallback01";
        taskEventService.subscribe(jobId, IndexJobEvent.builder()
                .jobId(jobId)
                .stage(IndexJobStage.CLONING.name())
                .progress(15)
                .build());
        assertThat(taskEventService.getActiveSubscriberCount(jobId)).isEqualTo(1);

        doThrow(new RuntimeException("redis down"))
                .when(stringRedisTemplate).convertAndSend(anyString(), anyString());

        taskEventService.publish(IndexJobEvent.builder()
                .jobId(jobId)
                .stage(IndexJobStage.FAILED.name())
                .progress(100)
                .message("模拟失败")
                .build());

        // 即使 Redis 不可用，降级本地直推后终态订阅仍被正常清理
        assertThat(taskEventService.getActiveSubscriberCount(jobId)).isZero();
    }
}

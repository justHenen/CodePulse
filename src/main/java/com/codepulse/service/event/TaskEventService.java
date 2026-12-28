package com.codepulse.service.event;

import com.codepulse.dto.IndexJobEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 基于 Redis Pub/Sub 与 Spring {@link SseEmitter} 的异步任务实时进度事件服务。
 * <p>
 * 生产者节点通过 Redis Pub/Sub 频道广播进度事件，所有 Web 节点订阅并定向推送给本地持有该 {@code jobId}
 * SSE 连接的客户端，实现多实例水平扩展下的无状态实时进度推送；同时在连接关闭、超时或终态时及时清理防泄漏。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TaskEventService implements MessageListener {

    /**
     * Redis Pub/Sub 广播频道名称。
     */
    public static final String INDEX_EVENT_CHANNEL = "codepulse:events:index-job";

    /**
     * 单个 SSE 连接默认超时时间（5 分钟，与 {@code spring.mvc.async.request-timeout} 对齐）。
     */
    private static final long SSE_TIMEOUT_MS = 300_000L;

    /**
     * Redis 字符串模板（构造器注入）。
     */
    private final StringRedisTemplate stringRedisTemplate;

    /**
     * Jackson 序列化器（构造器注入）。
     */
    private final ObjectMapper objectMapper;

    /**
     * 按任务 ID 维护当前节点存活的 SSE 订阅器集合。
     */
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> emittersByJobId = new ConcurrentHashMap<>();

    /**
     * 发布任务进度事件至 Redis Pub/Sub 频道（若 Redis 瞬态不可用则降级为本机直推）。
     *
     * @param event 任务进度事件载荷
     */
    public void publish(IndexJobEvent event) {
        if (event == null || event.getJobId() == null || event.getJobId().isBlank()) {
            return;
        }
        try {
            String json = objectMapper.writeValueAsString(event);
            stringRedisTemplate.convertAndSend(INDEX_EVENT_CHANNEL, json);
        } catch (Exception ex) {
            log.warn("发布任务事件至 Redis Pub/Sub 失败，已降级为本机 SSE 推送: jobId={}, reason={}",
                    event.getJobId(), ex.getMessage());
            dispatchLocal(event);
        }
    }

    /**
     * 订阅指定任务的 SSE 实时进度流，并在建连时立即下发最新快照避免前端首屏空等。
     *
     * @param jobId           任务 ID
     * @param initialSnapshot 数据库最新快照事件（可为 {@code null}）
     * @return 注册完成的 {@link SseEmitter}
     */
    public SseEmitter subscribe(String jobId, IndexJobEvent initialSnapshot) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        CopyOnWriteArrayList<SseEmitter> list = emittersByJobId.computeIfAbsent(jobId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);

        Runnable cleanup = () -> removeEmitter(jobId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> {
            cleanup.run();
            emitter.complete();
        });
        emitter.onError(ex -> cleanup.run());

        if (initialSnapshot != null) {
            boolean sent = sendEventQuietly(emitter, initialSnapshot);
            if (!sent) {
                removeEmitter(jobId, emitter);
            } else if (initialSnapshot.isTerminal()) {
                removeEmitter(jobId, emitter);
                emitter.complete();
            }
        }
        return emitter;
    }

    /**
     * 接收 Redis Pub/Sub 频道消息并路由至本地匹配的 SSE 订阅连接。
     *
     * @param message Redis 消息体
     * @param pattern 订阅频道字节
     */
    @Override
    public void onMessage(Message message, byte[] pattern) {
        if (message == null || message.getBody() == null) {
            return;
        }
        String payload = new String(message.getBody(), StandardCharsets.UTF_8);
        try {
            IndexJobEvent event = objectMapper.readValue(payload, IndexJobEvent.class);
            dispatchLocal(event);
        } catch (Exception ex) {
            log.warn("反序列化 Redis 任务进度事件失败: payload={}, reason={}", payload, ex.getMessage());
        }
    }

    /**
     * 向本机持有该任务 ID 的全部 SSE 客户端推送进度事件，并在终态时关闭连接。
     *
     * @param event 任务进度事件
     */
    public void dispatchLocal(IndexJobEvent event) {
        if (event == null || event.getJobId() == null) {
            return;
        }
        String jobId = event.getJobId();
        List<SseEmitter> emitters = emittersByJobId.get(jobId);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : emitters) {
            boolean ok = sendEventQuietly(emitter, event);
            if (!ok) {
                removeEmitter(jobId, emitter);
            } else if (event.isTerminal()) {
                removeEmitter(jobId, emitter);
                try {
                    emitter.complete();
                } catch (Exception ignored) {
                    // 连接已被对端提前关闭时忽略
                }
            }
        }
    }

    /**
     * 返回当前节点针对指定任务的活跃 SSE 连接数（主要用于监控与单元测试断言）。
     *
     * @param jobId 任务 ID
     * @return 活跃连接数
     */
    public int getActiveSubscriberCount(String jobId) {
        CopyOnWriteArrayList<SseEmitter> list = emittersByJobId.get(jobId);
        return list == null ? 0 : list.size();
    }

    private boolean sendEventQuietly(SseEmitter emitter, IndexJobEvent event) {
        try {
            emitter.send(SseEmitter.event()
                    .name("progress")
                    .id(event.getJobId() + "-" + event.getProgress() + "-" + event.getStage())
                    .data(event, MediaType.APPLICATION_JSON));
            return true;
        } catch (IOException | IllegalStateException ex) {
            log.debug("SSE 推送失败（客户端可能已断开）: jobId={}, reason={}", event.getJobId(), ex.getMessage());
            return false;
        }
    }

    private void removeEmitter(String jobId, SseEmitter emitter) {
        emittersByJobId.computeIfPresent(jobId, (key, list) -> {
            list.remove(emitter);
            return list.isEmpty() ? null : list;
        });
    }
}

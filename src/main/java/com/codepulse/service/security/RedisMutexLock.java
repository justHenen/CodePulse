package com.codepulse.service.security;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * 基于纯 Redis {@code SET NX PX} + Lua 验权释放的轻量短提交互斥锁（替代 Redisson 短锁）。
 * <p>
 * 仅用于毫秒级“查重 + 短事务入库”的提交期防双击场景，严禁用于长耗时执行链路；
 * 严格遵循“先事务提交、后在最外层 {@code finally} 释放锁”的并发安全边界。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RedisMutexLock {

    private static final long RETRY_SLEEP_MS = 40L;
    private static final DefaultRedisScript<Long> UNLOCK_IF_OWNER_SCRIPT = createUnlockScript();

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 在指定等待时间内尝试获取短互斥锁。
     *
     * @param lockKey  Redis 锁键
     * @param waitTime 最长等待时长
     * @param leaseTtl 锁自动过期时间（毫秒级提交场景默认 10 秒兜底）
     * @return 成功返回持有令牌的 {@link LockHandle}，超时未获取到返回 {@code null}
     * @throws InterruptedException 等待过程线程被中断
     */
    public LockHandle tryLock(String lockKey, Duration waitTime, Duration leaseTtl) throws InterruptedException {
        String token = UUID.randomUUID().toString();
        long deadlineNanos = System.nanoTime() + Math.max(0L, waitTime.toNanos());
        while (true) {
            Boolean acquired = stringRedisTemplate.opsForValue().setIfAbsent(lockKey, token, leaseTtl);
            if (Boolean.TRUE.equals(acquired)) {
                return new LockHandle(lockKey, token);
            }
            if (System.nanoTime() >= deadlineNanos) {
                return null;
            }
            Thread.sleep(RETRY_SLEEP_MS);
        }
    }

    /**
     * 原子验权释放短互斥锁（仅当锁值等于当前持有令牌时删除，防止误删他人锁）。
     *
     * @param handle 锁句柄（可为 {@code null}）
     */
    public void unlock(LockHandle handle) {
        if (handle == null) {
            return;
        }
        try {
            stringRedisTemplate.execute(UNLOCK_IF_OWNER_SCRIPT, List.of(handle.lockKey()), handle.token());
        } catch (Exception ex) {
            log.warn("释放 Redis 短提交互斥锁异常: lockKey={}, reason={}", handle.lockKey(), ex.getMessage());
        }
    }

    private static DefaultRedisScript<Long> createUnlockScript() {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setScriptText("""
                if redis.call('GET', KEYS[1]) == ARGV[1] then
                    return redis.call('DEL', KEYS[1])
                else
                    return 0
                end
                """);
        script.setResultType(Long.class);
        return script;
    }

    /**
     * 已成功获取的短互斥锁句柄。
     */
    public record LockHandle(String lockKey, String token) {
    }
}

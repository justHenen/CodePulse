package com.codepulse.service.security;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 基于纯 Redis Lua 脚本的精确滑动窗口限流与每日 AI 预算原子保险丝服务（零 Redisson 依赖）。
 * <p>
 * 纵深防刷策略：
 * <ul>
 *     <li>限流算法：采用 Redis 服务端 {@code TIME} + ZSET 精确滑动窗口 Lua 脚本，带全局唯一请求 member，
 *         消除多节点时钟漂移、同毫秒覆盖少计数与固定窗口 2 倍边界突发；</li>
 *     <li>每日 AI 预算保险丝：单条 Lua 脚本原子校验并扣减「全局每日总上限 + 单用户每日配额」，无并发竞态；</li>
 *     <li>精准退额：支持按预扣减时固化的 {@code quotaDate} 安全退还零 LLM 消耗路径（缓存复用、进行中续接、低分拒答），
 *         防跨零点退错天且永不退成负数。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RateLimitAndQuotaService {

    private static final String RL_PREFIX = "codepulse:rl:";
    private static final String USER_QUOTA_PREFIX = "codepulse:quota:ai:user:";
    private static final String GLOBAL_QUOTA_PREFIX = "codepulse:quota:ai:global:";
    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.BASIC_ISO_DATE;
    private static final long QUOTA_TTL_SECONDS = Duration.ofHours(36).toSeconds();

    /**
     * Redis 服务端时钟 + ZSET 精确滑动窗口限流 Lua 脚本。
     * <p>
     * KEYS[1] = 限流键；ARGV[1] = 最大允许次数；ARGV[2] = 窗口毫秒数；ARGV[3] = Key 过期毫秒数；ARGV[4] = 本次请求全局唯一后缀。
     * 返回 1 表示放行，0 表示触发限流。
     */
    private static final DefaultRedisScript<Long> SLIDING_WINDOW_RATE_LIMIT_SCRIPT = createLongScript("""
            local key = KEYS[1]
            local limit = tonumber(ARGV[1])
            local windowMs = tonumber(ARGV[2])
            local ttlMs = tonumber(ARGV[3])
            local uniqueSeq = ARGV[4]
            local t = redis.call('TIME')
            local nowMs = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local minScore = nowMs - windowMs
            redis.call('ZREMRANGEBYSCORE', key, '-inf', minScore)
            local current = redis.call('ZCARD', key)
            if current >= limit then
                redis.call('PEXPIRE', key, ttlMs)
                return 0
            end
            local member = tostring(nowMs) .. ':' .. uniqueSeq
            redis.call('ZADD', key, nowMs, member)
            redis.call('PEXPIRE', key, ttlMs)
            return 1
            """);

    /**
     * 每日 AI 额度双 Key（全局 + 单用户）单脚本原子校验并扣减 Lua。
     * <p>
     * KEYS[1] = 全局每日额度键；KEYS[2] = 单用户每日额度键；
     * ARGV[1] = 全局每日上限；ARGV[2] = 单用户每日上限；ARGV[3] = TTL 秒数。
     * 返回：1=扣减成功，-1=触发全局保险丝，-2=触发单用户上限。
     */
    private static final DefaultRedisScript<Long> CONSUME_DAILY_QUOTA_SCRIPT = createLongScript("""
            local globalKey = KEYS[1]
            local userKey = KEYS[2]
            local globalLimit = tonumber(ARGV[1])
            local userLimit = tonumber(ARGV[2])
            local ttlSeconds = tonumber(ARGV[3])
            local globalUsed = tonumber(redis.call('GET', globalKey) or '0')
            if globalUsed >= globalLimit then
                return -1
            end
            local userUsed = tonumber(redis.call('GET', userKey) or '0')
            if userUsed >= userLimit then
                return -2
            end
            local newGlobal = redis.call('INCR', globalKey)
            if newGlobal == 1 then
                redis.call('EXPIRE', globalKey, ttlSeconds)
            end
            local newUser = redis.call('INCR', userKey)
            if newUser == 1 then
                redis.call('EXPIRE', userKey, ttlSeconds)
            end
            return 1
            """);

    /**
     * 每日 AI 额度安全退额 Lua（仅在原计数 > 0 时递减，永不减为负数）。
     */
    private static final DefaultRedisScript<Long> REFUND_DAILY_QUOTA_SCRIPT = createLongScript("""
            local globalKey = KEYS[1]
            local userKey = KEYS[2]
            local refunded = 0
            local globalUsed = tonumber(redis.call('GET', globalKey) or '0')
            if globalUsed > 0 then
                redis.call('DECR', globalKey)
                refunded = 1
            end
            local userUsed = tonumber(redis.call('GET', userKey) or '0')
            if userUsed > 0 then
                redis.call('DECR', userKey)
                refunded = 1
            end
            return refunded
            """);

    private final String instanceId = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    private final AtomicLong requestSeq = new AtomicLong(0L);

    private final StringRedisTemplate stringRedisTemplate;
    private final CodePulseProperties properties;

    /**
     * 校验单 IP 注册限流（每小时精确滑动窗口），防脚本批量注册账号。
     *
     * @param clientIp 客户端 IP
     */
    public void checkRegisterRateLimit(String clientIp) {
        if (!isEnabled()) {
            return;
        }
        long limit = Math.max(1L, properties.getRateLimit().getRegisterPerIpPerHour());
        String key = RL_PREFIX + "register:ip:" + normalizeKeySegment(clientIp);
        acquireSlidingWindowOrThrow(key, limit, Duration.ofHours(1), Duration.ofHours(2),
                "当前 IP 注册过于频繁，请稍后再试");
    }

    /**
     * 校验单 IP 登录限流（每分钟精确滑动窗口），防密码暴力爆破。
     *
     * @param clientIp 客户端 IP
     */
    public void checkLoginRateLimit(String clientIp) {
        if (!isEnabled()) {
            return;
        }
        long limit = Math.max(1L, properties.getRateLimit().getLoginPerIpPerMinute());
        String key = RL_PREFIX + "login:ip:" + normalizeKeySegment(clientIp);
        acquireSlidingWindowOrThrow(key, limit, Duration.ofMinutes(1), Duration.ofMinutes(5),
                "登录尝试过于频繁，请 1 分钟后再试");
    }

    /**
     * 按用户与接口分级校验业务请求速率限制。
     *
     * @param userId 已认证用户 ID
     * @param bucket 接口限流分级
     */
    public void checkUserApiRateLimit(Long userId, ApiRateBucket bucket) {
        if (!isEnabled() || userId == null || bucket == null) {
            return;
        }
        CodePulseProperties.RateLimit cfg = properties.getRateLimit();
        long limit = switch (bucket) {
            case READ -> Math.max(1L, cfg.getReadPerUserPerMinute());
            case INDEX_SUBMIT -> Math.max(1L, cfg.getIndexSubmitPerUserPerMinute());
            case PR_SUBMIT -> Math.max(1L, cfg.getPrSubmitPerUserPerMinute());
            case QA_STREAM -> Math.max(1L, cfg.getQaStreamPerUserPerMinute());
        };
        String key = RL_PREFIX + bucket.name().toLowerCase() + ":u:" + userId;
        acquireSlidingWindowOrThrow(key, limit, Duration.ofMinutes(1), Duration.ofMinutes(5),
                "操作过于频繁，已触发速率限制，请稍后重试");
    }

    /**
     * 原子校验并扣减单用户与全局每日 AI 调用额度（总保险丝，防止上游大模型余额被刷穿）。
     *
     * @param userId 已认证用户 ID
     * @return 本次扣减归属的自然日字符串（{@code yyyyMMdd}），供后续零消耗路径精确退额使用；未启用限流时返回空串
     */
    public String consumeDailyAiQuota(Long userId) {
        if (!isEnabled() || userId == null) {
            return "";
        }
        CodePulseProperties.RateLimit cfg = properties.getRateLimit();
        long userLimit = Math.max(1L, cfg.getDailyAiQuotaPerUser());
        long globalLimit = Math.max(1L, cfg.getDailyAiQuotaGlobal());
        String day = currentQuotaDate();

        String globalKey = GLOBAL_QUOTA_PREFIX + day;
        String userKey = USER_QUOTA_PREFIX + userId + ":" + day;

        try {
            Long outcome = stringRedisTemplate.execute(
                    CONSUME_DAILY_QUOTA_SCRIPT,
                    List.of(globalKey, userKey),
                    String.valueOf(globalLimit),
                    String.valueOf(userLimit),
                    String.valueOf(QUOTA_TTL_SECONDS)
            );
            if (outcome == null) {
                throw new IllegalStateException("Redis Lua 每日额度脚本返回 null");
            }
            if (outcome == -1L) {
                log.warn("触发全局每日 AI 调用额度保险丝: day={}, limit={}", day, globalLimit);
                throw new BusinessException(429, "系统今日全局 AI 额度已达上限，为保护服务资源请明日再试");
            }
            if (outcome == -2L) {
                log.warn("触发单用户每日 AI 调用额度上限: userId={}, day={}, limit={}", userId, day, userLimit);
                throw new BusinessException(429, "您今日的 AI 分析额度（" + userLimit + " 次）已用完，请明日再试");
            }
            return day;
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            // 预算保护遵循 Fail-Closed 原则，Redis 不可用时拒绝放行高成本 AI 调用
            log.error("校验每日 AI 额度时 Redis 异常，已按 Fail-Closed 拒绝请求: userId={}, reason={}",
                    userId, ex.getMessage());
            throw new BusinessException(503, "额度校验服务暂时不可用，请稍后重试");
        }
    }

    /**
     * 按原始扣减自然日精准退还单次 AI 调用额度（仅用于零模型消耗的缓存复用、进行中续接与低分拒答路径）。
     * <p>
     * 必须显式传入扣减时记录的 {@code quotaDate}，防止跨零点退错到次日；退额失败仅记录日志不阻断主流程。
     *
     * @param userId    用户 ID
     * @param quotaDate 原始扣减归属自然日（{@code yyyyMMdd}）
     */
    public void refundDailyAiQuota(Long userId, String quotaDate) {
        if (!isEnabled() || userId == null || quotaDate == null || quotaDate.isBlank()) {
            return;
        }
        String normalizedDay = quotaDate.trim();
        String globalKey = GLOBAL_QUOTA_PREFIX + normalizedDay;
        String userKey = USER_QUOTA_PREFIX + userId + ":" + normalizedDay;
        try {
            stringRedisTemplate.execute(REFUND_DAILY_QUOTA_SCRIPT, List.of(globalKey, userKey));
            log.debug("已按原扣减日退还单次 AI 额度: userId={}, quotaDate={}", userId, normalizedDay);
        } catch (Exception ex) {
            log.warn("退还每日 AI 额度异常（不影响主流程）: userId={}, quotaDate={}, reason={}",
                    userId, normalizedDay, ex.getMessage());
        }
    }

    /**
     * 查询指定用户今日已消耗的 AI 调用次数（用于登录态视图展示）。
     *
     * @param userId 用户 ID
     * @return 今日已用次数
     */
    public long getUserDailyAiQuotaUsed(Long userId) {
        if (userId == null) {
            return 0L;
        }
        String key = USER_QUOTA_PREFIX + userId + ":" + currentQuotaDate();
        try {
            String raw = stringRedisTemplate.opsForValue().get(key);
            if (raw == null || raw.isBlank()) {
                return 0L;
            }
            return Math.max(0L, Long.parseLong(raw.trim()));
        } catch (Exception ex) {
            log.debug("读取用户今日 AI 配额计数失败: userId={}, reason={}", userId, ex.getMessage());
            return 0L;
        }
    }

    /**
     * 返回当前自然日标识（{@code yyyyMMdd}）。
     *
     * @return 自然日字符串
     */
    public String currentQuotaDate() {
        return LocalDate.now().format(DAY_FMT);
    }

    private void acquireSlidingWindowOrThrow(String key,
                                             long limit,
                                             Duration window,
                                             Duration keyTtl,
                                             String rejectedMessage) {
        String uniqueMemberSuffix = instanceId + "-" + requestSeq.incrementAndGet();
        try {
            Long allowed = stringRedisTemplate.execute(
                    SLIDING_WINDOW_RATE_LIMIT_SCRIPT,
                    List.of(key),
                    String.valueOf(limit),
                    String.valueOf(window.toMillis()),
                    String.valueOf(Math.max(window.toMillis(), keyTtl.toMillis())),
                    uniqueMemberSuffix
            );
            if (allowed == null) {
                throw new IllegalStateException("Redis Lua 滑动窗口限流脚本返回 null");
            }
            if (allowed != 1L) {
                log.warn("触发 Redis Lua 精确滑动窗口限流拦截: key={}, limit={}/{}", key, limit, window);
                throw new BusinessException(429, rejectedMessage);
            }
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            log.error("执行 Redis Lua 限流校验失败，按 Fail-Closed 拦截请求: key={}, reason={}", key, ex.getMessage());
            throw new BusinessException(503, "限流防护服务暂时不可用，请稍后重试");
        }
    }

    private static DefaultRedisScript<Long> createLongScript(String luaSource) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setScriptText(luaSource);
        script.setResultType(Long.class);
        return script;
    }

    private boolean isEnabled() {
        return properties.getRateLimit().isEnabled();
    }

    private String normalizeKeySegment(String raw) {
        if (raw == null || raw.isBlank()) {
            return "unknown";
        }
        String cleaned = raw.trim().replaceAll("[^A-Za-z0-9.:_-]", "_");
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }

    /**
     * 业务接口限流分级。
     */
    public enum ApiRateBucket {
        /**
         * 只读查询类接口（仓库列表、符号分页、历史报告、Trace 统计等）。
         */
        READ,
        /**
         * 提交远程仓库异步 AST 索引任务。
         */
        INDEX_SUBMIT,
        /**
         * 提交远程 PR 异步智能审查任务。
         */
        PR_SUBMIT,
        /**
         * 流式架构问答接口。
         */
        QA_STREAM
    }
}

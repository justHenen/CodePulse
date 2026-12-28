package com.codepulse.service.retrieval;

import com.codepulse.service.security.RedisMutexLock;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 混合检索结果 Redis 缓存服务（负责缓存 Key 构造、版本号逻辑失效、防穿透/防击穿/防雪崩与容错降级）。
 * <p>
 * 设计要点：
 * <ul>
 *     <li><b>物理隔离与逻辑失效</b>：缓存 Key 绑定 {@code repoId + commitSha + indexVersion + 参数指纹(SHA-256)}。
 *         代码更新时 {@code commitSha} 变化自然命中新 Key；同一 Commit 强制重建时通过 {@code INCR} 递增版本号键实现 O(1) 逻辑失效，
 *         旧数据由 TTL 自然过期，严禁使用 {@code KEYS}/{@code SCAN} 批量删键；</li>
 *     <li><b>版本号过期策略</b>：版本号键 TTL 固定为 7 天（604,800 秒），远大于数据缓存最大 TTL（35 分钟 = 2,100 秒），
 *         且每次 {@code INCR} 均刷新过期时间。版本号绝不能早于数据缓存过期，否则版本号归零后会重新命中尚未过期的旧版本脏缓存；</li>
 *     <li><b>缓存三防</b>：空结果写入 60～75 秒短 TTL（防穿透）；正常结果写入 30 分钟 + 0～300 秒随机抖动 TTL（防雪崩）；
 *         未命中时复用 {@link RedisMutexLock} 加短互斥锁（等待 2 秒、租约 15 秒）并做二次检查（防击穿）；</li>
 *     <li><b>全链路降级容错</b>：Redis 读写、版本号查询、加锁或 JSON 反序列化异常均只记 warn 日志并平滑回退原检索流程，不阻塞问答。</li>
 * </ul>
 */
@Slf4j
@Service
public class RetrievalCacheService {

    static final String CACHE_KEY_PREFIX = "codepulse:retrieval:cache:";
    static final String VERSION_KEY_PREFIX = "codepulse:retrieval:ver:";
    static final String LOCK_KEY_PREFIX = "codepulse:lock:retrieval:";

    /**
     * 正常非空检索结果基础 TTL（30 分钟）。
     */
    static final long DATA_TTL_BASE_SECONDS = 1800L;

    /**
     * 正常非空检索结果随机抖动上限（0～300 秒，防缓存雪崩，总计 30～35 分钟）。
     */
    static final long DATA_TTL_JITTER_SECONDS = 300L;

    /**
     * 正常检索但结果为空的基础 TTL（60 秒，防缓存穿透）。
     */
    static final long EMPTY_TTL_BASE_SECONDS = 60L;

    /**
     * 空结果随机抖动上限（0～15 秒，总计 60～75 秒）。
     */
    static final long EMPTY_TTL_JITTER_SECONDS = 15L;

    /**
     * 索引版本号键 TTL（7 天）。
     * 必须远大于数据缓存最大 TTL（35 分钟），防止版本号先过期归零导致重新命中尚未过期的旧缓存。
     */
    static final Duration VERSION_TTL = Duration.ofDays(7);

    /**
     * 防击穿互斥锁最长等待时间（2 秒）：兼顾并发回源合并与等待超时快速降级直查。
     */
    static final Duration LOCK_WAIT_TIME = Duration.ofSeconds(2);

    /**
     * 防击穿互斥锁自动过期租约（15 秒）：覆盖常规单次双路召回 + Rerank 耗时，
     * 即使极端慢查询触发锁过期，最坏后果也仅是重复计算一次只读检索，不会损坏数据。
     */
    static final Duration LOCK_LEASE_TTL = Duration.ofSeconds(15);

    /**
     * 防击穿等锁期间轮询检查缓存的退避间隔（25 毫秒）：
     * 首线程回源写入缓存后，所有等待线程可直接并发读缓存返回，避免逐个抢锁释放造成的串行护航效应（Lock Convoy）。
     */
    static final long LOCK_POLL_SLEEP_MS = 25L;

    private final StringRedisTemplate stringRedisTemplate;
    private final RedisMutexLock redisMutexLock;
    private final ObjectMapper objectMapper;
    private final Duration lockWaitTime;
    private final long lockPollSleepMs;

    /**
     * Spring 主构造器（使用生产默认 2 秒等锁超时与 25 毫秒缓存轮询退避）。
     */
    @org.springframework.beans.factory.annotation.Autowired
    public RetrievalCacheService(StringRedisTemplate stringRedisTemplate,
                                 RedisMutexLock redisMutexLock,
                                 ObjectMapper objectMapper) {
        this(stringRedisTemplate, redisMutexLock, objectMapper, LOCK_WAIT_TIME, LOCK_POLL_SLEEP_MS);
    }

    /**
     * 包级可见构造器（允许单元测试注入短等待阈值快速验证等锁超时与缓存协同返回）。
     */
    RetrievalCacheService(StringRedisTemplate stringRedisTemplate,
                          RedisMutexLock redisMutexLock,
                          ObjectMapper objectMapper,
                          Duration lockWaitTime,
                          long lockPollSleepMs) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.redisMutexLock = redisMutexLock;
        this.objectMapper = objectMapper;
        this.lockWaitTime = lockWaitTime == null ? LOCK_WAIT_TIME : lockWaitTime;
        this.lockPollSleepMs = Math.max(1L, lockPollSleepMs);
    }

    /**
     * 解析当前检索请求对应的完整缓存 Key（内部查询 Redis 索引版本号）。
     * <p>
     * 若版本号键在 Redis 中不存在，视作初始版本 {@code 0}；
     * 若 Redis 通信异常或版本号值损坏，返回 {@link Optional#empty()}，调用方直接跳过缓存走原检索流程，避免误用版本 0 命中脏数据。
     *
     * @param repoId         仓库主键 ID
     * @param commitSha      归一化后的 Commit SHA
     * @param trimmedQuery   已执行 {@code trim()} 的检索问题
     * @param languageFilter 可选语言过滤
     * @param finalTopK      最终返回条数上限
     * @param vectorTopK     向量召回条数上限
     * @param keywordTopK    关键词召回条数上限
     * @param rrfK           RRF 平滑常数
     * @param rerankLimit    送入 Rerank 的候选上限
     * @return 缓存 Key；Redis 异常时返回 {@link Optional#empty()}
     */
    public Optional<String> resolveCacheKey(Long repoId,
                                            String commitSha,
                                            String trimmedQuery,
                                            String languageFilter,
                                            int finalTopK,
                                            int vectorTopK,
                                            int keywordTopK,
                                            int rrfK,
                                            int rerankLimit) {
        Optional<Long> versionOpt = getIndexVersion(repoId, commitSha);
        if (versionOpt.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(buildCacheKey(
                repoId, commitSha, versionOpt.get(), trimmedQuery, languageFilter,
                finalTopK, vectorTopK, keywordTopK, rrfK, rerankLimit));
    }

    /**
     * 按确定性规则拼装混合检索缓存 Key。
     * <p>
     * 问题仅做 {@code trim()} 归一化（不做语义匹配），语言过滤统一做 {@code trim().toLowerCase(Locale.ROOT)}，
     * 与检索配置参数一起计算 SHA-256 摘要，保证不同检索配置与不同参数绝不串缓存。
     *
     * @param repoId         仓库主键 ID
     * @param commitSha      目标 Commit SHA
     * @param indexVersion   当前 Commit 的逻辑索引版本号
     * @param trimmedQuery   已 {@code trim()} 的问题文本
     * @param languageFilter 可选语言过滤
     * @param finalTopK      最终返回条数上限
     * @param vectorTopK     向量召回条数上限
     * @param keywordTopK    关键词召回条数上限
     * @param rrfK           RRF 平滑常数
     * @param rerankLimit    Rerank 候选条数上限
     * @return 规范化 Redis 缓存 Key
     */
    public String buildCacheKey(Long repoId,
                                String commitSha,
                                long indexVersion,
                                String trimmedQuery,
                                String languageFilter,
                                int finalTopK,
                                int vectorTopK,
                                int keywordTopK,
                                int rrfK,
                                int rerankLimit) {
        String normalizedCommit = commitSha == null ? "" : commitSha.trim();
        String normalizedQuery = trimmedQuery == null ? "" : trimmedQuery.trim();
        String normalizedLang = (languageFilter == null || languageFilter.isBlank())
                ? ""
                : languageFilter.trim().toLowerCase(Locale.ROOT);

        // 语言过滤带长度前缀，中间 5 项均为纯整数，末尾为问题文本，数学上单射无拼接歧义
        String fingerprintInput = normalizedLang.length() + ":" + normalizedLang
                + "|" + finalTopK
                + "|" + vectorTopK
                + "|" + keywordTopK
                + "|" + rrfK
                + "|" + rerankLimit
                + "|" + normalizedQuery;
        String queryHash = sha256Hex(fingerprintInput);
        return CACHE_KEY_PREFIX + repoId + ":" + normalizedCommit + ":v" + indexVersion + ":" + queryHash;
    }

    /**
     * 读取缓存结果并反序列化；Redis 异常或 JSON 损坏时记录告警并返回空，降级走原检索流程。
     *
     * @param cacheKey 完整缓存 Key
     * @return 命中且反序列化成功时返回结果，否则返回 {@link Optional#empty()}
     */
    public Optional<HybridRetrievalService.HybridRetrievalResult> get(String cacheKey) {
        if (cacheKey == null || cacheKey.isBlank()) {
            return Optional.empty();
        }
        try {
            String rawJson = stringRedisTemplate.opsForValue().get(cacheKey);
            if (rawJson == null || rawJson.isBlank()) {
                return Optional.empty();
            }
            HybridRetrievalService.HybridRetrievalResult result = objectMapper.readValue(
                    rawJson, HybridRetrievalService.HybridRetrievalResult.class);
            if (result == null || result.candidates() == null) {
                log.warn("混合检索缓存内容结构不完整，已忽略并回源检索: cacheKey={}", cacheKey);
                return Optional.empty();
            }
            return Optional.of(result);
        } catch (Exception ex) {
            log.warn("读取或反序列化混合检索缓存失败，降级走原检索流程: cacheKey={}, reason={}", cacheKey, ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 写入混合检索缓存结果（空结果写入 60～75 秒短 TTL 防穿透，非空结果写入 30～35 分钟随机抖动 TTL 防雪崩）。
     *
     * @param cacheKey 完整缓存 Key
     * @param result   完整未降级的检索结果
     */
    public void put(String cacheKey, HybridRetrievalService.HybridRetrievalResult result) {
        if (cacheKey == null || cacheKey.isBlank() || result == null) {
            return;
        }
        try {
            String json = objectMapper.writeValueAsString(result);
            boolean emptyResult = result.candidates() == null || result.candidates().isEmpty();
            Duration ttl = emptyResult
                    ? Duration.ofSeconds(EMPTY_TTL_BASE_SECONDS + nextJitterSeconds(EMPTY_TTL_JITTER_SECONDS))
                    : Duration.ofSeconds(DATA_TTL_BASE_SECONDS + nextJitterSeconds(DATA_TTL_JITTER_SECONDS));
            stringRedisTemplate.opsForValue().set(cacheKey, json, ttl);
        } catch (Exception ex) {
            log.warn("写入混合检索缓存失败（不影响本次检索返回）: cacheKey={}, reason={}", cacheKey, ex.getMessage());
        }
    }

    /**
     * 为指定缓存 Key 尝试获取防击穿互斥锁，或在等待期间一旦其他线程回源写完缓存即并发直接返回缓存结果。
     * <p>
     * 相比纯盲等互斥锁，该机制消除高并发下等待线程逐个“抢锁 → 读缓存 → 解锁”的串行护航效应（Lock Convoy），
     * 并在等锁超时瞬间执行一次兜底缓存读取，避免刚写好的缓存仍被超时线程击穿回源。
     *
     * @param cacheKey 完整缓存 Key
     * @return 协同结果：可能已拿到锁（{@code lockHandle != null}）、等待期间直接命中缓存（{@code cachedResult != null}）或超时降级直查
     */
    public LockOrCacheResult acquireLockOrAwaitCache(String cacheKey) {
        if (cacheKey == null || cacheKey.isBlank()) {
            return LockOrCacheResult.timedOut();
        }
        String lockKey = buildLockKey(cacheKey);
        long deadlineNanos = System.nanoTime() + Math.max(0L, lockWaitTime.toNanos());
        try {
            while (true) {
                RedisMutexLock.LockHandle handle = redisMutexLock.tryLock(lockKey, Duration.ZERO, LOCK_LEASE_TTL);
                if (handle != null) {
                    return LockOrCacheResult.locked(handle);
                }
                if (System.nanoTime() >= deadlineNanos) {
                    // 等锁超时前做一次兜底查缓存，命中则无需击穿回源
                    Optional<HybridRetrievalService.HybridRetrievalResult> finalHit = get(cacheKey);
                    return finalHit.map(LockOrCacheResult::cached).orElseGet(LockOrCacheResult::timedOut);
                }
                Thread.sleep(lockPollSleepMs);
                // 等待期间只要首线程已写入缓存，所有等待线程直接并发返回，不再排队争抢锁
                Optional<HybridRetrievalService.HybridRetrievalResult> waitHit = get(cacheKey);
                if (waitHit.isPresent()) {
                    return LockOrCacheResult.cached(waitHit.get());
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("等待混合检索防击穿互斥锁时线程被中断，直接执行原检索: lockKey={}", lockKey);
            return LockOrCacheResult.timedOut();
        } catch (Exception ex) {
            log.warn("获取混合检索防击穿互斥锁异常，直接执行原检索: lockKey={}, reason={}", lockKey, ex.getMessage());
            return LockOrCacheResult.timedOut();
        }
    }

    /**
     * 为指定缓存 Key 尝试获取防击穿互斥锁。
     * <p>
     * 等锁超时、线程中断或 Redis 异常时均返回 {@code null}，由调用方直接执行原检索流程，不报错。
     *
     * @param cacheKey 完整缓存 Key
     * @return 成功返回锁句柄，未拿到或异常返回 {@code null}
     */
    public RedisMutexLock.LockHandle tryLock(String cacheKey) {
        if (cacheKey == null || cacheKey.isBlank()) {
            return null;
        }
        String lockKey = buildLockKey(cacheKey);
        try {
            return redisMutexLock.tryLock(lockKey, lockWaitTime, LOCK_LEASE_TTL);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("等待混合检索防击穿互斥锁时线程被中断，直接执行原检索: lockKey={}", lockKey);
            return null;
        } catch (Exception ex) {
            log.warn("获取混合检索防击穿互斥锁异常，直接执行原检索: lockKey={}, reason={}", lockKey, ex.getMessage());
            return null;
        }
    }

    /**
     * 防击穿互斥锁与等待期缓存读取的协同结果。
     */
    public record LockOrCacheResult(
            RedisMutexLock.LockHandle lockHandle,
            HybridRetrievalService.HybridRetrievalResult cachedResult
    ) {
        public static LockOrCacheResult locked(RedisMutexLock.LockHandle handle) {
            return new LockOrCacheResult(handle, null);
        }

        public static LockOrCacheResult cached(HybridRetrievalService.HybridRetrievalResult result) {
            return new LockOrCacheResult(null, result);
        }

        public static LockOrCacheResult timedOut() {
            return new LockOrCacheResult(null, null);
        }
    }

    /**
     * 释放防击穿互斥锁（空句柄安全忽略）。
     *
     * @param handle 锁句柄
     */
    public void unlock(RedisMutexLock.LockHandle handle) {
        if (handle == null) {
            return;
        }
        redisMutexLock.unlock(handle);
    }

    /**
     * 递增指定仓库与 Commit 的检索缓存逻辑版本号，并刷新 7 天过期时间（在索引数据库事务提交后调用）。
     * <p>
     * 严禁在数据库事务内调用本方法；若 Redis 故障仅记 warn 日志，不阻断索引任务完成，
     * 此时最坏的缓存不一致窗口由数据缓存最大 TTL（35 分钟）严格限定。
     *
     * @param repoId    仓库主键 ID
     * @param commitSha 已完成索引落库的 Commit SHA
     */
    public void bumpIndexVersion(Long repoId, String commitSha) {
        if (repoId == null || commitSha == null || commitSha.isBlank()) {
            return;
        }
        String normalizedCommit = commitSha.trim();
        String verKey = buildVersionKey(repoId, normalizedCommit);
        try {
            Long newVersion = stringRedisTemplate.opsForValue().increment(verKey);
            // 每次递增同步刷新 7 天 TTL，确保版本号绝对晚于任意数据缓存（最大 35 分钟）过期
            stringRedisTemplate.expire(verKey, VERSION_TTL);
            log.info("已递增混合检索缓存索引版本号: repoId={}, commit={}, version={}",
                    repoId, shortSha(normalizedCommit), newVersion);
        } catch (Exception ex) {
            log.warn("递增混合检索缓存索引版本号失败（不影响索引任务，旧缓存将由最大 35 分钟 TTL 自然过期兜底）: repoId={}, commit={}, reason={}",
                    repoId, shortSha(normalizedCommit), ex.getMessage());
        }
    }

    /**
     * 查询当前 {@code repoId + commitSha} 的索引版本号；键不存在时返回 {@code 0}，Redis 异常或值非法时返回空。
     */
    Optional<Long> getIndexVersion(Long repoId, String commitSha) {
        String verKey = buildVersionKey(repoId, commitSha == null ? "" : commitSha.trim());
        try {
            String raw = stringRedisTemplate.opsForValue().get(verKey);
            if (raw == null || raw.isBlank()) {
                return Optional.of(0L);
            }
            return Optional.of(Long.parseLong(raw.trim()));
        } catch (Exception ex) {
            log.warn("查询混合检索缓存版本号失败，跳过缓存直接回源检索: verKey={}, reason={}", verKey, ex.getMessage());
            return Optional.empty();
        }
    }

    String buildVersionKey(Long repoId, String commitSha) {
        return VERSION_KEY_PREFIX + repoId + ":" + commitSha;
    }

    String buildLockKey(String cacheKey) {
        String suffix = cacheKey.startsWith(CACHE_KEY_PREFIX)
                ? cacheKey.substring(CACHE_KEY_PREFIX.length())
                : cacheKey;
        return LOCK_KEY_PREFIX + suffix;
    }

    private long nextJitterSeconds(long maxInclusive) {
        if (maxInclusive <= 0L) {
            return 0L;
        }
        return ThreadLocalRandom.current().nextLong(maxInclusive + 1L);
    }

    private String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JDK 缺少 SHA-256 摘要实现", ex);
        }
    }

    private String shortSha(String sha) {
        return sha.length() <= 8 ? sha : sha.substring(0, 8);
    }
}

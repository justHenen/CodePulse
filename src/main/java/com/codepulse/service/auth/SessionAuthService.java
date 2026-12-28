package com.codepulse.service.auth;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.codepulse.config.CodePulseProperties;
import com.codepulse.dto.AuthLoginRequest;
import com.codepulse.dto.AuthRegisterRequest;
import com.codepulse.dto.AuthSessionVO;
import com.codepulse.entity.UserAccount;
import com.codepulse.exception.BusinessException;
import com.codepulse.mapper.UserAccountMapper;
import com.codepulse.service.security.RateLimitAndQuotaService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;

/**
 * 标准用户注册、登录与 Redis Session + HttpOnly Cookie 会话管理服务。
 * <p>
 * 遵循 Fail-Closed 安全原则：
 * <ul>
 *     <li>密码仅存储 {@link PasswordHasher} 慢哈希值，严禁明文落库或外泄；</li>
 *     <li>会话凭证采用 256-bit 密码学随机数并下发 {@code HttpOnly; SameSite=Lax} Cookie，杜绝前端手填 API Token 与 XSS 盗取；</li>
 *     <li>平台身份与外部代码托管平台完全解耦，预留 {@code authChannel} 供未来无缝扩展多平台 OAuth。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SessionAuthService {

    private static final String SESSION_KEY_PREFIX = "codepulse:auth:session:";
    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final String ROLE_USER = "USER";
    private static final String CHANNEL_LOCAL = "LOCAL_PASSWORD";

    private final SecureRandom secureRandom = new SecureRandom();

    private final UserAccountMapper userAccountMapper;
    private final PasswordHasher passwordHasher;
    private final StringRedisTemplate stringRedisTemplate;
    private final TransactionTemplate transactionTemplate;
    private final RateLimitAndQuotaService rateLimitAndQuotaService;
    private final CodePulseProperties properties;
    private final ObjectMapper objectMapper;

    /**
     * 自助注册新账号并立即签发 HttpOnly 会话 Cookie。
     *
     * @param request  注册参数
     * @param clientIp 客户端 IP（用于每小时注册频控防刷号）
     * @param response HTTP 响应对象（写入 {@code Set-Cookie}）
     * @return 登录态与额度摘要视图
     */
    public AuthSessionVO register(AuthRegisterRequest request, String clientIp, HttpServletResponse response) {
        if (!properties.getAuth().isAllowRegister()) {
            throw new BusinessException(403, "当前系统已关闭开放注册，请联系管理员");
        }
        rateLimitAndQuotaService.checkRegisterRateLimit(clientIp);

        String normalizedUsername = request.getUsername().trim().toLowerCase(Locale.ROOT);
        String displayName = (request.getDisplayName() != null && !request.getDisplayName().isBlank())
                ? request.getDisplayName().trim()
                : request.getUsername().trim();

        // 在事务外执行 CPU 密集型 PBKDF2 慢哈希，避免拉长数据库事务持有时间
        String passwordHash = passwordHasher.hash(request.getPassword());

        UserAccount created;
        try {
            created = transactionTemplate.execute(status -> {
                UserAccount existing = userAccountMapper.selectOne(new LambdaQueryWrapper<UserAccount>()
                        .eq(UserAccount::getUsername, normalizedUsername));
                if (existing != null) {
                    throw new BusinessException(409, "用户名 " + normalizedUsername + " 已被注册，请更换用户名或直接登录");
                }
                UserAccount entity = UserAccount.builder()
                        .username(normalizedUsername)
                        .displayName(displayName)
                        .passwordHash(passwordHash)
                        .role(ROLE_USER)
                        .status(STATUS_ACTIVE)
                        .build();
                userAccountMapper.insert(entity);
                return entity;
            });
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(409, "用户名 " + normalizedUsername + " 已被注册，请更换用户名或直接登录");
        }

        if (created == null || created.getId() == null) {
            throw new BusinessException(500, "注册账号失败，请稍后重试");
        }
        AuthPrincipal principal = toPrincipal(created);
        issueSessionCookie(principal, response);
        log.info("新用户注册并登录成功: userId={}, username={}", created.getId(), created.getUsername());
        return buildSessionVO(principal);
    }

    /**
     * 校验账号密码并签发 HttpOnly 会话 Cookie。
     *
     * @param request  登录参数
     * @param clientIp 客户端 IP（用于防暴力撞库限频）
     * @param response HTTP 响应对象
     * @return 登录态与额度摘要视图
     */
    public AuthSessionVO login(AuthLoginRequest request, String clientIp, HttpServletResponse response) {
        rateLimitAndQuotaService.checkLoginRateLimit(clientIp);

        String normalizedUsername = request.getUsername().trim().toLowerCase(Locale.ROOT);
        UserAccount account = userAccountMapper.selectOne(new LambdaQueryWrapper<UserAccount>()
                .eq(UserAccount::getUsername, normalizedUsername));
        if (account == null || !passwordHasher.matches(request.getPassword(), account.getPasswordHash())) {
            // 统一错误文案防止探测用户名是否存在
            throw new BusinessException(401, "用户名或密码错误");
        }
        if (!STATUS_ACTIVE.equalsIgnoreCase(account.getStatus())) {
            throw new BusinessException(403, "该账号已被禁用，请联系管理员");
        }

        AuthPrincipal principal = toPrincipal(account);
        issueSessionCookie(principal, response);
        log.info("用户登录成功: userId={}, username={}", account.getId(), account.getUsername());
        return buildSessionVO(principal);
    }

    /**
     * 退出登录：注销 Redis 会话并下发过期 Cookie 清理浏览器凭证。
     *
     * @param request  HTTP 请求
     * @param response HTTP 响应
     */
    public void logout(HttpServletRequest request, HttpServletResponse response) {
        String sessionId = extractSessionId(request);
        if (sessionId != null && !sessionId.isBlank()) {
            try {
                stringRedisTemplate.delete(SESSION_KEY_PREFIX + sessionId);
            } catch (Exception ex) {
                log.warn("注销 Redis 会话异常: reason={}", ex.getMessage());
            }
        }
        clearSessionCookie(response);
    }

    /**
     * 从请求 Cookie 中解析并验证 Redis 登录态（Fail-Closed：缺失、过期或 Redis 异常一律返回空）。
     *
     * @param request HTTP 请求
     * @return 已认证主体（有效时同时触发滑动续期）
     */
    public Optional<AuthPrincipal> resolveAuthenticatedPrincipal(HttpServletRequest request) {
        String sessionId = extractSessionId(request);
        if (sessionId == null || sessionId.isBlank() || sessionId.length() > 128) {
            return Optional.empty();
        }
        String key = SESSION_KEY_PREFIX + sessionId;
        try {
            String raw = stringRedisTemplate.opsForValue().get(key);
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            AuthPrincipal principal = objectMapper.readValue(raw, AuthPrincipal.class);
            if (principal == null || principal.userId() == null) {
                return Optional.empty();
            }
            // 活跃请求触发滑动续期
            stringRedisTemplate.expire(key, resolveSessionTtl());
            return Optional.of(principal);
        } catch (Exception ex) {
            log.warn("读取或解析 Redis 登录态失败（按 Fail-Closed 拒绝）: reason={}", ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 构建当前登录态与每日 AI 额度摘要视图。
     *
     * @param principal 已认证主体（未登录传 {@code null}）
     * @return 会话视图对象
     */
    public AuthSessionVO buildSessionVO(AuthPrincipal principal) {
        long dailyLimit = Math.max(1L, properties.getRateLimit().getDailyAiQuotaPerUser());
        boolean authEnabled = properties.getAuth().isEnabled();
        boolean allowRegister = properties.getAuth().isAllowRegister();
        if (principal == null) {
            return AuthSessionVO.builder()
                    .authenticated(false)
                    .authEnabled(authEnabled)
                    .allowRegister(allowRegister)
                    .dailyAiQuotaLimit(dailyLimit)
                    .dailyAiQuotaUsed(0L)
                    .dailyAiQuotaRemaining(dailyLimit)
                    .build();
        }
        long used = rateLimitAndQuotaService.getUserDailyAiQuotaUsed(principal.userId());
        return AuthSessionVO.builder()
                .authenticated(true)
                .authEnabled(authEnabled)
                .allowRegister(allowRegister)
                .userId(principal.userId())
                .username(principal.username())
                .displayName(principal.displayName())
                .role(principal.role())
                .dailyAiQuotaLimit(dailyLimit)
                .dailyAiQuotaUsed(used)
                .dailyAiQuotaRemaining(Math.max(0L, dailyLimit - used))
                .build();
    }

    /**
     * 提取客户端 IP（仅取直连地址与标准首跳代理头，避免超长伪造值）。
     *
     * @param request HTTP 请求
     * @return 客户端 IP
     */
    public String resolveClientIp(HttpServletRequest request) {
        if (request == null) {
            return "unknown";
        }
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            int comma = xff.indexOf(',');
            String first = (comma >= 0 ? xff.substring(0, comma) : xff).trim();
            if (!first.isBlank()) {
                return first;
            }
        }
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        String remoteAddr = request.getRemoteAddr();
        return remoteAddr != null ? remoteAddr : "unknown";
    }

    private void issueSessionCookie(AuthPrincipal principal, HttpServletResponse response) {
        String sessionId = generateSessionId();
        Duration ttl = resolveSessionTtl();
        try {
            String json = objectMapper.writeValueAsString(principal);
            stringRedisTemplate.opsForValue().set(SESSION_KEY_PREFIX + sessionId, json, ttl);
        } catch (Exception ex) {
            log.error("写入 Redis 登录会话失败: userId={}, reason={}", principal.userId(), ex.getMessage());
            throw new BusinessException(503, "会话服务暂时不可用，请检查 Redis 连接状态");
        }

        ResponseCookie cookie = ResponseCookie.from(resolveCookieName(), sessionId)
                .httpOnly(true)
                .secure(properties.getAuth().isCookieSecure())
                .sameSite("Lax")
                .path("/")
                .maxAge(ttl)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    private void clearSessionCookie(HttpServletResponse response) {
        ResponseCookie expired = ResponseCookie.from(resolveCookieName(), "")
                .httpOnly(true)
                .secure(properties.getAuth().isCookieSecure())
                .sameSite("Lax")
                .path("/")
                .maxAge(Duration.ZERO)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, expired.toString());
    }

    private String extractSessionId(HttpServletRequest request) {
        if (request == null || request.getCookies() == null) {
            return null;
        }
        String targetName = resolveCookieName();
        for (Cookie cookie : request.getCookies()) {
            if (targetName.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }

    private String generateSessionId() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private Duration resolveSessionTtl() {
        long hours = Math.max(1L, properties.getAuth().getSessionTtlHours());
        return Duration.ofHours(hours);
    }

    private String resolveCookieName() {
        String name = properties.getAuth().getCookieName();
        return (name == null || name.isBlank()) ? "CP_SESSION" : name.trim();
    }

    private AuthPrincipal toPrincipal(UserAccount account) {
        return new AuthPrincipal(
                account.getId(),
                account.getUsername(),
                account.getDisplayName(),
                account.getRole(),
                CHANNEL_LOCAL
        );
    }
}

package com.codepulse.interceptor;

import com.codepulse.common.Result;
import com.codepulse.config.CodePulseProperties;
import com.codepulse.exception.BusinessException;
import com.codepulse.service.auth.AuthContext;
import com.codepulse.service.auth.AuthPrincipal;
import com.codepulse.service.auth.SessionAuthService;
import com.codepulse.service.security.RateLimitAndQuotaService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.AsyncHandlerInterceptor;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * 统一会话鉴权、同源防 CSRF 与分级限流/每日 AI 预算拦截器。
 * <p>
 * <ul>
 *     <li>基于 Redis Session + {@code HttpOnly; SameSite=Lax} Cookie 执行 Fail-Closed 鉴权，零前端手填 API Token；</li>
 *     <li>对状态变更与 AI 请求执行 {@code Origin/Referer} 同源校验防跨站伪造；</li>
 *     <li>按用户与接口级别执行 Redis Lua 精确滑动窗口限流，并对 AI 推理/索引提交叠加单用户与全局每日配额原子保险丝；</li>
 *     <li>{@code afterCompletion} 无条件清理 {@link AuthContext}，杜绝 {@code ThreadLocal} 跨请求串号泄漏。</li>
 * </ul>
 */
@Slf4j
@RequiredArgsConstructor
public class SessionAuthInterceptor implements AsyncHandlerInterceptor {

    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    private final SessionAuthService sessionAuthService;
    private final RateLimitAndQuotaService rateLimitAndQuotaService;
    private final CodePulseProperties properties;
    private final ObjectMapper objectMapper;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        boolean passed = false;
        try {
            String method = request.getMethod() == null ? "GET" : request.getMethod().toUpperCase(Locale.ROOT);
            if ("OPTIONS".equals(method)) {
                passed = true;
                return true;
            }
            String path = request.getRequestURI();
            if (isPublicEndpoint(path)) {
                passed = true;
                return true;
            }

            // 1. Fail-Closed 鉴权校验
            if (properties.getAuth().isEnabled()) {
                Optional<AuthPrincipal> principalOpt = sessionAuthService.resolveAuthenticatedPrincipal(request);
                if (principalOpt.isEmpty()) {
                    writeErrorJson(response, 401, "未登录或登录态已过期，请先登录");
                    return false;
                }
                AuthContext.set(principalOpt.get());
            }

            // 2. 写请求同源校验（防 CSRF）
            if (properties.getAuth().isSameOriginCheck() && !SAFE_METHODS.contains(method)) {
                if (!isSameOriginRequest(request)) {
                    log.warn("拦截跨站来源请求: method={}, path={}, origin={}, referer={}",
                            method, path, request.getHeader("Origin"), request.getHeader("Referer"));
                    writeErrorJson(response, 403, "拒绝跨站来源请求（同源安全校验未通过）");
                    return false;
                }
            }

            // 3. 分级限流与每日 AI 额度保险丝
            AuthPrincipal principal = AuthContext.get();
            if (principal != null && properties.getRateLimit().isEnabled()) {
                try {
                    RateLimitAndQuotaService.ApiRateBucket bucket = resolveBucket(method, path);
                    rateLimitAndQuotaService.checkUserApiRateLimit(principal.userId(), bucket);
                    if (isAiCostEndpoint(method, path)) {
                        String quotaDate = rateLimitAndQuotaService.consumeDailyAiQuota(principal.userId());
                        AuthContext.setQuotaDate(quotaDate);
                    }
                } catch (BusinessException ex) {
                    writeErrorJson(response, ex.getCode(), ex.getMessage());
                    return false;
                }
            }

            passed = true;
            return true;
        } finally {
            // preHandle 返回 false 或抛异常时 Spring MVC 不会回调当前拦截器的 afterCompletion，必须在此主动清理防串号
            if (!passed) {
                AuthContext.clear();
            }
        }
    }

    @Override
    public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response, Object handler) {
        // SSE / 异步请求切出 Servlet 容器线程时立即释放 ThreadLocal，杜绝线程池复用串号
        AuthContext.clear();
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        AuthContext.clear();
    }

    private boolean isPublicEndpoint(String path) {
        if (path == null) {
            return false;
        }
        return "/api/system/health".equals(path)
                || path.startsWith("/api/auth/");
    }

    private RateLimitAndQuotaService.ApiRateBucket resolveBucket(String method, String path) {
        if ("POST".equals(method)) {
            if ("/api/repos/index".equals(path)) {
                return RateLimitAndQuotaService.ApiRateBucket.INDEX_SUBMIT;
            }
            if ("/api/pr-reviews".equals(path)) {
                return RateLimitAndQuotaService.ApiRateBucket.PR_SUBMIT;
            }
            if ("/api/qa/ask/stream".equals(path)) {
                return RateLimitAndQuotaService.ApiRateBucket.QA_STREAM;
            }
        }
        return RateLimitAndQuotaService.ApiRateBucket.READ;
    }

    private boolean isAiCostEndpoint(String method, String path) {
        if (!"POST".equals(method) || path == null) {
            return false;
        }
        return "/api/qa/ask/stream".equals(path)
                || "/api/pr-reviews".equals(path)
                || "/api/repos/index".equals(path);
    }

    private boolean isSameOriginRequest(HttpServletRequest request) {
        String origin = request.getHeader("Origin");
        String referer = request.getHeader("Referer");
        if ((origin == null || origin.isBlank()) && (referer == null || referer.isBlank())) {
            // 同源非浏览器客户端或未发送 Origin/Referer 时放行（已受 HttpOnly Cookie 保护）
            return true;
        }
        String expectedHost = resolveExpectedHost(request);
        if (expectedHost == null || expectedHost.isBlank()) {
            return false;
        }
        if (origin != null && !origin.isBlank()) {
            return matchesHost(origin, expectedHost);
        }
        return matchesHost(referer, expectedHost);
    }

    private String resolveExpectedHost(HttpServletRequest request) {
        String forwardedHost = request.getHeader("X-Forwarded-Host");
        if (forwardedHost != null && !forwardedHost.isBlank()) {
            return extractHostOnly(forwardedHost.split(",")[0].trim());
        }
        String hostHeader = request.getHeader("Host");
        if (hostHeader != null && !hostHeader.isBlank()) {
            return extractHostOnly(hostHeader.trim());
        }
        return request.getServerName();
    }

    private String extractHostOnly(String hostPort) {
        if (hostPort == null) {
            return "";
        }
        int colon = hostPort.lastIndexOf(':');
        if (colon > 0 && !hostPort.endsWith("]")) {
            return hostPort.substring(0, colon).toLowerCase(Locale.ROOT);
        }
        return hostPort.toLowerCase(Locale.ROOT);
    }

    private boolean matchesHost(String urlHeader, String expectedHost) {
        try {
            URI uri = URI.create(urlHeader.trim());
            String host = uri.getHost();
            return host != null && host.equalsIgnoreCase(expectedHost);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private void writeErrorJson(HttpServletResponse response, int statusCode, String message) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        int httpStatus = (statusCode >= 400 && statusCode <= 599) ? statusCode : 400;
        response.setStatus(httpStatus);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(objectMapper.writeValueAsString(Result.fail(statusCode, message)));
        response.getWriter().flush();
    }
}

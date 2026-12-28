package com.codepulse;

import com.codepulse.config.AiProperties;
import com.codepulse.config.CodePulseProperties;
import com.codepulse.config.WebMvcConfig;
import com.codepulse.controller.AuthController;
import com.codepulse.controller.QaController;
import com.codepulse.controller.SystemController;
import com.codepulse.dto.AuthSessionVO;
import com.codepulse.exception.BusinessException;
import com.codepulse.exception.GlobalExceptionHandler;
import com.codepulse.interceptor.SessionAuthInterceptor;
import com.codepulse.service.auth.AuthContext;
import com.codepulse.service.auth.AuthPrincipal;
import com.codepulse.service.auth.SessionAuthService;
import com.codepulse.service.qa.ArchitectureQaService;
import com.codepulse.service.security.RateLimitAndQuotaService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 登录态鉴权、同源防 CSRF、分级限流与每日 AI 配额保险丝 Web 切片测试。
 */
@WebMvcTest({AuthController.class, SystemController.class, QaController.class})
@Import({
        CodePulseProperties.class,
        AiProperties.class,
        WebMvcConfig.class,
        GlobalExceptionHandler.class
})
@TestPropertySource(properties = {
        "codepulse.auth.enabled=true",
        "codepulse.auth.same-origin-check=true",
        "codepulse.rate-limit.enabled=true"
})
class AuthAndRateLimitWebTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private SessionAuthService sessionAuthService;

    @MockitoBean
    private RateLimitAndQuotaService rateLimitAndQuotaService;

    @MockitoBean
    private ArchitectureQaService architectureQaService;

    @Test
    void shouldAllowHealthWithoutLoginAndRejectProtectedApiWith401() throws Exception {
        mockMvc.perform(get("/api/system/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        when(sessionAuthService.resolveAuthenticatedPrincipal(any())).thenReturn(Optional.empty());

        mockMvc.perform(get("/api/system/info"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));

        assertThat(AuthContext.get()).isNull();
    }

    @Test
    void shouldBlockCrossOriginWriteRequestWith403EvenWhenAuthenticated() throws Exception {
        AuthPrincipal user = new AuthPrincipal(1L, "alice", "Alice", "USER", "LOCAL_PASSWORD");
        when(sessionAuthService.resolveAuthenticatedPrincipal(any())).thenReturn(Optional.of(user));

        mockMvc.perform(post("/api/qa/ask/stream")
                        .cookie(new Cookie("CP_SESSION", "valid-session"))
                        .header("Host", "localhost:8080")
                        .header("Origin", "https://evil.example.com")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repoId\":1,\"question\":\"hello\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));

        assertThat(AuthContext.get()).isNull();
    }

    @Test
    void shouldEnforceRateLimitAndDailyAiQuotaAndClearThreadLocal() throws Exception {
        AuthPrincipal user = new AuthPrincipal(2L, "bob", "Bob", "USER", "LOCAL_PASSWORD");
        when(sessionAuthService.resolveAuthenticatedPrincipal(any())).thenReturn(Optional.of(user));

        // 1. 触发单用户每日 AI 额度熔断返回 429
        doThrow(new BusinessException(429, "您今日的 AI 分析额度已用完"))
                .when(rateLimitAndQuotaService).consumeDailyAiQuota(2L);

        mockMvc.perform(post("/api/qa/ask/stream")
                        .cookie(new Cookie("CP_SESSION", "valid-session"))
                        .header("Host", "localhost:8080")
                        .header("Origin", "http://localhost:8080")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repoId\":1,\"question\":\"鉴权实现\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(429));

        verify(rateLimitAndQuotaService).checkUserApiRateLimit(2L, RateLimitAndQuotaService.ApiRateBucket.QA_STREAM);
        assertThat(AuthContext.get()).isNull();
    }

    @Test
    void shouldAllowAuthenticatedSameOriginQaStreamAndAuthEndpoints() throws Exception {
        AuthPrincipal user = new AuthPrincipal(3L, "charlie", "Charlie", "USER", "LOCAL_PASSWORD");
        when(sessionAuthService.resolveAuthenticatedPrincipal(any())).thenReturn(Optional.of(user));
        when(sessionAuthService.buildSessionVO(user)).thenReturn(AuthSessionVO.builder()
                .authenticated(true)
                .authEnabled(true)
                .userId(3L)
                .username("charlie")
                .dailyAiQuotaLimit(80)
                .dailyAiQuotaUsed(5)
                .dailyAiQuotaRemaining(75)
                .build());

        mockMvc.perform(get("/api/auth/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.authenticated").value(true))
                .andExpect(jsonPath("$.data.dailyAiQuotaRemaining").value(75));

        SseEmitter emitter = new SseEmitter(1000L);
        emitter.complete();
        when(architectureQaService.askStream(any())).thenReturn(emitter);

        mockMvc.perform(post("/api/qa/ask/stream")
                        .cookie(new Cookie("CP_SESSION", "valid-session"))
                        .header("Host", "localhost:8080")
                        .header("Origin", "http://localhost:8080")
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .content("{\"repoId\":1,\"question\":\"核心入口\"}"))
                .andExpect(request().asyncStarted());

        verify(rateLimitAndQuotaService).consumeDailyAiQuota(eq(3L));
        assertThat(AuthContext.get()).isNull();
    }
}

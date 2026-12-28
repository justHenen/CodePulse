package com.codepulse.config;

import com.codepulse.interceptor.SessionAuthInterceptor;
import com.codepulse.service.auth.SessionAuthService;
import com.codepulse.service.security.RateLimitAndQuotaService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Spring WebMVC 扩展配置（严格实现 {@link WebMvcConfigurer}，严禁添加 {@code @EnableWebMvc}）。
 * <p>
 * 注册全链路会话鉴权与分级限流拦截器，覆盖全部 {@code /api/**} 业务接口。
 */
@Configuration
@RequiredArgsConstructor
public class WebMvcConfig implements WebMvcConfigurer {

    private final ObjectProvider<SessionAuthService> sessionAuthServiceProvider;
    private final ObjectProvider<RateLimitAndQuotaService> rateLimitServiceProvider;
    private final ObjectProvider<CodePulseProperties> propertiesProvider;
    private final ObjectProvider<ObjectMapper> objectMapperProvider;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        SessionAuthService authService = sessionAuthServiceProvider.getIfAvailable();
        RateLimitAndQuotaService rateLimitService = rateLimitServiceProvider.getIfAvailable();
        CodePulseProperties properties = propertiesProvider.getIfAvailable();
        ObjectMapper objectMapper = objectMapperProvider.getIfAvailable();
        if (authService != null && rateLimitService != null && properties != null && objectMapper != null) {
            registry.addInterceptor(new SessionAuthInterceptor(authService, rateLimitService, properties, objectMapper))
                    .addPathPatterns("/api/**")
                    .excludePathPatterns("/api/system/health");
        }
    }
}

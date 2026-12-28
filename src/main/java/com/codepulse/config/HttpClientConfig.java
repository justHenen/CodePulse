package com.codepulse.config;

import lombok.RequiredArgsConstructor;
import okhttp3.OkHttpClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * 通用 HTTP 客户端（OkHttp）配置类。
 * <p>
 * 供 Qdrant 向量数据库 REST 调用、Rerank 与 GitHub API 请求复用连接池。
 */
@Configuration
@RequiredArgsConstructor
public class HttpClientConfig {

    /**
     * AI 与 Qdrant 配置（构造器注入）。
     */
    private final AiProperties aiProperties;

    /**
     * 注册全局线程安全的 {@link OkHttpClient} 单例 Bean。
     *
     * @return 配置了合理连接与读写超时的 OkHttp 客户端
     */
    @Bean
    public OkHttpClient okHttpClient() {
        long readTimeoutSec = Math.max(30L, aiProperties.getSiliconflow().getTimeoutSeconds());
        return new OkHttpClient.Builder()
                .connectTimeout(Duration.ofSeconds(15))
                .readTimeout(Duration.ofSeconds(readTimeoutSec))
                .writeTimeout(Duration.ofSeconds(60))
                .retryOnConnectionFailure(true)
                .build();
    }
}

package com.codepulse.service.eval;

import com.codepulse.config.AiProperties;
import com.codepulse.config.CodePulseProperties;
import com.codepulse.exception.BusinessException;
import com.codepulse.service.qa.LlmChatService;
import com.codepulse.service.security.AiConcurrencyGuard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link PrReviewLiveEvalTest} 配置装配离线单测（不开启 Live、不加载 {@code .env}、仅使用本地 HTTP 桩与假密钥）。
 */
class PrReviewLiveEvalConfigTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private HttpServer stubServer;
    private final List<CapturedEvalRequest> capturedRequests = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        capturedRequests.clear();
        stubServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubServer.createContext("/", this::handleChatRequest);
        stubServer.start();
    }

    @AfterEach
    void tearDown() {
        if (stubServer != null) {
            stubServer.stop(0);
        }
    }

    @Test
    void shouldRecognizeIndependentLlmGatewayAndLlmChatModelWithoutLoadingDotEnv() {
        String llmUrl = "http://127.0.0.1:" + stubServer.getAddress().getPort() + "/compatible-mode/v1";
        Map<String, String> env = Map.of(
                "LLM_BASE_URL", "  " + llmUrl + "  ",
                "LLM_API_KEY", "  fake-eval-dashscope-key  ",
                "LLM_CHAT_MODEL", "  deepseek-v4.1-flash-1017  "
        );

        AiProperties props = PrReviewLiveEvalTest.assembleAiProperties(k -> null, env::get, Map.of());
        LlmChatService service = new LlmChatService(props, new AiConcurrencyGuard(new CodePulseProperties()));

        assertThat(service.isApiKeyConfigured()).isTrue();
        assertThat(service.getChatModelName()).isEqualTo("deepseek-v4.1-flash-1017");
        assertThat(service.generateAnswer("sys", "diff")).isEqualTo("eval-stub-ok");

        assertThat(capturedRequests).hasSize(1);
        CapturedEvalRequest req = capturedRequests.get(0);
        assertThat(req.path()).isEqualTo("/compatible-mode/v1/chat/completions");
        assertThat(req.authorization()).isEqualTo("Bearer fake-eval-dashscope-key");
        assertThat(req.model()).isEqualTo("deepseek-v4.1-flash-1017");
    }

    @Test
    void shouldPreserveLegacySiliconFlowGatewayAndModelCompatibility() {
        String sfUrl = "http://127.0.0.1:" + stubServer.getAddress().getPort() + "/sf/v1";
        Map<String, String> dotEnv = Map.of(
                "SILICONFLOW_BASE_URL", sfUrl,
                "SILICONFLOW_API_KEY", "fake-eval-sf-key",
                "SILICONFLOW_CHAT_MODEL", "deepseek-ai/DeepSeek-V3.2"
        );

        AiProperties props = PrReviewLiveEvalTest.assembleAiProperties(k -> null, k -> null, dotEnv);
        LlmChatService service = new LlmChatService(props, new AiConcurrencyGuard(new CodePulseProperties()));

        assertThat(service.isApiKeyConfigured()).isTrue();
        assertThat(service.generateAnswer("sys", "diff")).isEqualTo("eval-stub-ok");

        assertThat(capturedRequests).hasSize(1);
        CapturedEvalRequest req = capturedRequests.get(0);
        assertThat(req.path()).isEqualTo("/sf/v1/chat/completions");
        assertThat(req.authorization()).isEqualTo("Bearer fake-eval-sf-key");
        assertThat(req.model()).isEqualTo("deepseek-ai/DeepSeek-V3.2");
    }

    @Test
    void shouldPrioritizeExplicitEvalModelPropertyOverLlmAndLegacyChatModel() {
        Map<String, String> propsMap = Map.of("codepulse.eval.model", "explicit-cli-model");
        Map<String, String> envMap = Map.of(
                "LLM_CHAT_MODEL", "env-llm-model",
                "SILICONFLOW_CHAT_MODEL", "env-legacy-model"
        );
        Map<String, String> dotEnvMap = Map.of(
                "LLM_CHAT_MODEL", "dotenv-llm-model",
                "SILICONFLOW_CHAT_MODEL", "dotenv-legacy-model"
        );

        // 1. 显式 -Dcodepulse.eval.model 最高优先
        AiProperties p1 = PrReviewLiveEvalTest.assembleAiProperties(propsMap::get, envMap::get, dotEnvMap);
        assertThat(p1.getSiliconflow().getChatModel()).isEqualTo("explicit-cli-model");

        // 2. 无 -D 时环境变量 LLM_CHAT_MODEL 优先于旧 SILICONFLOW_CHAT_MODEL 与 dotEnv
        AiProperties p2 = PrReviewLiveEvalTest.assembleAiProperties(k -> null, envMap::get, dotEnvMap);
        assertThat(p2.getSiliconflow().getChatModel()).isEqualTo("env-llm-model");

        // 3. 环境变量仅配旧 SILICONFLOW_CHAT_MODEL 时优先于 dotEnv 中的 LLM_CHAT_MODEL
        AiProperties p3 = PrReviewLiveEvalTest.assembleAiProperties(
                k -> null, Map.of("SILICONFLOW_CHAT_MODEL", "env-legacy-model")::get, dotEnvMap);
        assertThat(p3.getSiliconflow().getChatModel()).isEqualTo("env-legacy-model");

        // 4. 仅 dotEnv 同时存在时 LLM_CHAT_MODEL 优先于旧 SILICONFLOW_CHAT_MODEL
        AiProperties p4 = PrReviewLiveEvalTest.assembleAiProperties(k -> null, k -> null, dotEnvMap);
        assertThat(p4.getSiliconflow().getChatModel()).isEqualTo("dotenv-llm-model");

        // 5. 全部留空时沿用默认模型且绝不加载项目根 .env
        AiProperties p5 = PrReviewLiveEvalTest.assembleAiProperties(k -> null, k -> null, Map.of());
        assertThat(p5.getLlm().getBaseUrl()).isEmpty();
        assertThat(p5.getLlm().getApiKey()).isEmpty();
        assertThat(p5.getSiliconflow().getApiKey()).isEmpty();
        assertThat(p5.getSiliconflow().getChatModel()).isEqualTo("deepseek-ai/DeepSeek-V4.1-Flash");
    }

    @Test
    void shouldRejectHalfConfiguredIndependentGatewayInEvalAssembly() {
        String llmUrl = "http://127.0.0.1:" + stubServer.getAddress().getPort() + "/compatible-mode/v1";
        Map<String, String> env = Map.of(
                "LLM_BASE_URL", llmUrl,
                "SILICONFLOW_API_KEY", "fake-sf-key-should-not-leak"
        );

        AiProperties props = PrReviewLiveEvalTest.assembleAiProperties(k -> null, env::get, Map.of());
        LlmChatService service = new LlmChatService(props, new AiConcurrencyGuard(new CodePulseProperties()));

        assertThat(service.isApiKeyConfigured()).isFalse();
        assertThatThrownBy(() -> service.generateAnswer("sys", "diff"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode()).isEqualTo(503));
        assertThat(capturedRequests).isEmpty();
    }

    @Test
    void shouldShadowLowerPriorityKeyWhenHigherPriorityOverridesWithBlankAndReturn503WithZeroRequests() {
        String newUrl = "http://127.0.0.1:" + stubServer.getAddress().getPort() + "/new-gw/v1";
        Map<String, String> dotEnv = Map.of(
                "LLM_BASE_URL", "http://127.0.0.1:" + stubServer.getAddress().getPort() + "/old-gw/v1",
                "LLM_API_KEY", "fake-old-dotenv-key-must-not-leak",
                "SILICONFLOW_BASE_URL", "http://127.0.0.1:" + stubServer.getAddress().getPort() + "/sf/v1",
                "SILICONFLOW_API_KEY", "fake-sf-key"
        );

        // 进程环境变量给出新 URL + 显式空白 Key，不得回退读取 dotEnv 中的旧 LLM_API_KEY
        Map<String, String> env = Map.of(
                "LLM_BASE_URL", newUrl,
                "LLM_API_KEY", "   "
        );
        AiProperties envShadowProps = PrReviewLiveEvalTest.assembleAiProperties(k -> null, env::get, dotEnv);
        LlmChatService envShadowService = new LlmChatService(envShadowProps, new AiConcurrencyGuard(new CodePulseProperties()));
        assertThat(envShadowProps.getLlm().getBaseUrl()).isEqualTo(newUrl);
        assertThat(envShadowProps.getLlm().getApiKey()).isEmpty();
        assertThat(envShadowService.isApiKeyConfigured()).isFalse();
        assertThatThrownBy(() -> envShadowService.generateAnswer("sys", "diff"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode()).isEqualTo(503));

        // -D 给出显式空 URL + 新 Key，同样不得回退读取 env/dotEnv 中的旧 LLM_BASE_URL
        Map<String, String> sysProps = Map.of(
                "llm.base.url", "",
                "llm.api.key", "fake-new-prop-key"
        );
        AiProperties propShadowProps = PrReviewLiveEvalTest.assembleAiProperties(sysProps::get, k -> null, dotEnv);
        LlmChatService propShadowService = new LlmChatService(propShadowProps, new AiConcurrencyGuard(new CodePulseProperties()));
        assertThat(propShadowProps.getLlm().getBaseUrl()).isEmpty();
        assertThat(propShadowProps.getLlm().getApiKey()).isEqualTo("fake-new-prop-key");
        assertThat(propShadowService.isApiKeyConfigured()).isFalse();
        assertThatThrownBy(() -> propShadowService.generateAnswer("sys", "diff"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode()).isEqualTo(503));

        assertThat(capturedRequests).isEmpty();
    }

    @Test
    void shouldFallbackToSiliconFlowWhenHigherPriorityExplicitlyBlanksBothLlmProperties() {
        String sfUrl = "http://127.0.0.1:" + stubServer.getAddress().getPort() + "/sf/v1";
        Map<String, String> dotEnv = Map.of(
                "LLM_BASE_URL", "http://127.0.0.1:" + stubServer.getAddress().getPort() + "/old-gw/v1",
                "LLM_API_KEY", "fake-old-dotenv-key",
                "SILICONFLOW_BASE_URL", sfUrl,
                "SILICONFLOW_API_KEY", "fake-sf-fallback-key"
        );
        Map<String, String> env = Map.of(
                "LLM_BASE_URL", "  ",
                "LLM_API_KEY", ""
        );

        AiProperties props = PrReviewLiveEvalTest.assembleAiProperties(k -> null, env::get, dotEnv);
        LlmChatService service = new LlmChatService(props, new AiConcurrencyGuard(new CodePulseProperties()));

        assertThat(props.getLlm().getBaseUrl()).isEmpty();
        assertThat(props.getLlm().getApiKey()).isEmpty();
        assertThat(service.isApiKeyConfigured()).isTrue();
        assertThat(service.generateAnswer("sys", "diff")).isEqualTo("eval-stub-ok");

        assertThat(capturedRequests).hasSize(1);
        CapturedEvalRequest req = capturedRequests.get(0);
        assertThat(req.path()).isEqualTo("/sf/v1/chat/completions");
        assertThat(req.authorization()).isEqualTo("Bearer fake-sf-fallback-key");
        assertThat(req.model()).isEqualTo("deepseek-ai/DeepSeek-V4.1-Flash");
    }

    private void handleChatRequest(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        String rawBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        JsonNode body = OBJECT_MAPPER.readTree(rawBody);
        String model = body.path("model").asText("");
        capturedRequests.add(new CapturedEvalRequest(path, auth, model));

        String resp = """
                {
                  "id": "chatcmpl-eval-1",
                  "object": "chat.completion",
                  "created": 1700000000,
                  "model": "%s",
                  "choices": [
                    {
                      "index": 0,
                      "message": {
                        "role": "assistant",
                        "content": "eval-stub-ok"
                      },
                      "finish_reason": "stop"
                    }
                  ],
                  "usage": {"prompt_tokens": 5, "completion_tokens": 3, "total_tokens": 8}
                }
                """.formatted(model);
        byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private record CapturedEvalRequest(String path, String authorization, String model) {
    }
}

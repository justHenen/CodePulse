package com.codepulse.service.qa;

import com.codepulse.config.AiProperties;
import com.codepulse.config.CodePulseProperties;
import com.codepulse.exception.BusinessException;
import com.codepulse.service.retrieval.RetrievedCodeCandidate;
import com.codepulse.service.retrieval.SiliconFlowRerankService;
import com.codepulse.service.security.AiConcurrencyGuard;
import com.codepulse.service.vector.EmbeddingService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.AbstractEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 独立 Chat 网关（{@code LLM_BASE_URL} + {@code LLM_API_KEY}）离线单测。
 * <p>
 * 基于本地 JDK {@link HttpServer} 桩与假密钥，覆盖：
 * <ul>
 *     <li>独立网关成对配置对同步对话、PR Tool Calling、流式 SSE 的真实请求地址、鉴权头与模型名；</li>
 *     <li>空白/未配回退硅基流动默认网关；</li>
 *     <li>单项缺失懒校验 503 拦截且零外发请求（防止跨供应商密钥泄漏）；</li>
 *     <li>独立网关故障时不自动跨网关重试至硅基流动；</li>
 *     <li>有效配置变更时同步/流式双模型缓存热切换；</li>
 *     <li>Embedding、Rerank 与 Qdrant 配置隔离；</li>
 *     <li>密钥零泄漏至 {@code toString()}、异常消息与 {@code application-dev.yml} 纯内存绑定（不加载 {@code .env}）。</li>
 * </ul>
 */
class LlmChatServiceGatewayTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private GatewayStub independentStub;
    private GatewayStub siliconFlowStub;

    @BeforeEach
    void setUp() throws IOException {
        independentStub = new GatewayStub("independent");
        siliconFlowStub = new GatewayStub("siliconflow");
    }

    @AfterEach
    void tearDown() {
        if (independentStub != null) {
            independentStub.close();
        }
        if (siliconFlowStub != null) {
            siliconFlowStub.close();
        }
    }

    @Test
    void independentGatewayShouldRouteSyncToolsAndStreamWithTrimmedUrlKeyAndModel() throws Exception {
        AiProperties props = new AiProperties();
        props.getLlm().setBaseUrl("  " + independentStub.baseUrl("/compatible-mode/v1") + "  ");
        props.getLlm().setApiKey("  fake-dashscope-key-001  ");
        props.getSiliconflow().setBaseUrl(siliconFlowStub.baseUrl("/sf/v1"));
        props.getSiliconflow().setApiKey("fake-sf-key-001");
        props.getSiliconflow().setChatModel("  deepseek-v4.1-flash-1017  ");

        LlmChatService service = newService(props);
        assertThat(service.isApiKeyConfigured()).isTrue();
        assertThat(service.getChatModelName()).isEqualTo("deepseek-v4.1-flash-1017");

        // 1. 同步对话
        String syncAnswer = service.generateAnswer("system prompt", "sync question");
        assertThat(syncAnswer).isEqualTo("independent-sync-ok");

        // 2. PR Tool Calling
        List<ChatMessage> messages = List.of(
                SystemMessage.from("review system"),
                UserMessage.from("review diff")
        );
        ToolSpecification toolSpec = ToolSpecification.builder()
                .name("lookup_method_callers")
                .description("查找调用方")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("symbol", "符号名")
                        .required("symbol")
                        .build())
                .build();
        AiMessage toolResponse = service.chatWithTools(messages, List.of(toolSpec));
        assertThat(toolResponse.hasToolExecutionRequests()).isTrue();
        assertThat(toolResponse.toolExecutionRequests()).hasSize(1);
        assertThat(toolResponse.toolExecutionRequests().get(0).name()).isEqualTo("lookup_method_callers");

        // 3. 流式 SSE 问答
        String streamedAnswer = invokeStreamAndAwait(service, "stream system", "stream question");
        assertThat(streamedAnswer).isEqualTo("independent-chunk-1 independent-chunk-2");

        // 核验全部 3 次真实 HTTP 请求均打到独立网关且携带 trim 后的假密钥与模型名，硅基流动 0 请求
        assertThat(siliconFlowStub.requests()).isEmpty();
        assertThat(independentStub.requests()).hasSize(3);

        CapturedRequest syncReq = independentStub.requests().get(0);
        assertThat(syncReq.path()).isEqualTo("/compatible-mode/v1/chat/completions");
        assertThat(syncReq.authorization()).isEqualTo("Bearer fake-dashscope-key-001");
        assertThat(syncReq.body().path("model").asText()).isEqualTo("deepseek-v4.1-flash-1017");
        assertThat(syncReq.body().path("stream").asBoolean(false)).isFalse();

        CapturedRequest toolReq = independentStub.requests().get(1);
        assertThat(toolReq.path()).isEqualTo("/compatible-mode/v1/chat/completions");
        assertThat(toolReq.authorization()).isEqualTo("Bearer fake-dashscope-key-001");
        assertThat(toolReq.body().path("model").asText()).isEqualTo("deepseek-v4.1-flash-1017");
        assertThat(toolReq.body().path("tools").isArray()).isTrue();
        assertThat(toolReq.body().path("tools")).isNotEmpty();

        CapturedRequest streamReq = independentStub.requests().get(2);
        assertThat(streamReq.path()).isEqualTo("/compatible-mode/v1/chat/completions");
        assertThat(streamReq.authorization()).isEqualTo("Bearer fake-dashscope-key-001");
        assertThat(streamReq.body().path("model").asText()).isEqualTo("deepseek-v4.1-flash-1017");
        assertThat(streamReq.body().path("stream").asBoolean(false)).isTrue();
        assertThat(streamReq.body().path("enable_thinking").asBoolean(true)).isFalse();
    }

    @Test
    void blankOrUnsetIndependentGatewayShouldFallbackToSiliconFlow() throws Exception {
        AiProperties props = new AiProperties();
        props.getLlm().setBaseUrl("   ");
        props.getLlm().setApiKey("\t  ");
        props.getSiliconflow().setBaseUrl("  " + siliconFlowStub.baseUrl("/sf/v1") + "  ");
        props.getSiliconflow().setApiKey("  fake-sf-fallback-key  ");

        LlmChatService service = newService(props);
        assertThat(service.isApiKeyConfigured()).isTrue();

        assertThat(service.generateAnswer("sys", "q1")).isEqualTo("siliconflow-sync-ok");
        AiMessage toolMsg = service.chatWithTools(
                List.of(SystemMessage.from("sys"), UserMessage.from("q2")),
                List.of(ToolSpecification.builder().name("read_code_lines").description("读源码").build())
        );
        assertThat(toolMsg.hasToolExecutionRequests()).isTrue();
        assertThat(invokeStreamAndAwait(service, "sys", "q3"))
                .isEqualTo("siliconflow-chunk-1 siliconflow-chunk-2");

        assertThat(independentStub.requests()).isEmpty();
        assertThat(siliconFlowStub.requests()).hasSize(3);
        for (CapturedRequest req : siliconFlowStub.requests()) {
            assertThat(req.path()).isEqualTo("/sf/v1/chat/completions");
            assertThat(req.authorization()).isEqualTo("Bearer fake-sf-fallback-key");
            assertThat(req.body().path("model").asText()).isEqualTo("deepseek-ai/DeepSeek-V4.1-Flash");
        }
    }

    @Test
    void halfConfiguredIndependentGatewayShouldFailLazilyWith503AndSendNoRequest() {
        // 场景 A：仅配 LLM_BASE_URL，缺少 LLM_API_KEY（即使硅基流动完整配置也必须拦截）
        AiProperties onlyUrlProps = new AiProperties();
        onlyUrlProps.getLlm().setBaseUrl(independentStub.baseUrl("/compatible-mode/v1"));
        onlyUrlProps.getLlm().setApiKey("   ");
        onlyUrlProps.getSiliconflow().setBaseUrl(siliconFlowStub.baseUrl("/sf/v1"));
        onlyUrlProps.getSiliconflow().setApiKey("fake-sf-secret-never-send");

        LlmChatService onlyUrlService = newService(onlyUrlProps);
        assertThat(onlyUrlService.isApiKeyConfigured()).isFalse();
        assertAllPathsThrow503WithoutSecrets(onlyUrlService, "fake-sf-secret-never-send");

        // 场景 B：仅配 LLM_API_KEY，缺少 LLM_BASE_URL
        AiProperties onlyKeyProps = new AiProperties();
        onlyKeyProps.getLlm().setBaseUrl("  ");
        onlyKeyProps.getLlm().setApiKey("fake-llm-secret-never-send");
        onlyKeyProps.getSiliconflow().setBaseUrl(siliconFlowStub.baseUrl("/sf/v1"));
        onlyKeyProps.getSiliconflow().setApiKey("fake-sf-secret-never-send");

        LlmChatService onlyKeyService = newService(onlyKeyProps);
        assertThat(onlyKeyService.isApiKeyConfigured()).isFalse();
        assertAllPathsThrow503WithoutSecrets(onlyKeyService, "fake-llm-secret-never-send");

        // 场景 C：独立网关与硅基流动密钥均未配置
        AiProperties emptyProps = new AiProperties();
        emptyProps.getSiliconflow().setBaseUrl(siliconFlowStub.baseUrl("/sf/v1"));
        emptyProps.getSiliconflow().setApiKey(" ");

        LlmChatService emptyService = newService(emptyProps);
        assertThat(emptyService.isApiKeyConfigured()).isFalse();
        assertAllPathsThrow503WithoutSecrets(emptyService, "fake-");

        assertThat(independentStub.requests()).isEmpty();
        assertThat(siliconFlowStub.requests()).isEmpty();
    }

    @Test
    void independentGatewayErrorShouldNotFallbackAcrossGateways() throws Exception {
        independentStub.setForcedStatusCode(401);

        AiProperties props = new AiProperties();
        props.getLlm().setBaseUrl(independentStub.baseUrl("/compatible-mode/v1"));
        props.getLlm().setApiKey("fake-dashscope-bad-key");
        props.getSiliconflow().setBaseUrl(siliconFlowStub.baseUrl("/sf/v1"));
        props.getSiliconflow().setApiKey("fake-sf-healthy-key");

        LlmChatService service = newService(props);

        assertThatThrownBy(() -> service.generateAnswer("sys", "q1"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode()).isEqualTo(502));

        assertThatThrownBy(() -> service.chatWithTools(
                List.of(SystemMessage.from("sys"), UserMessage.from("q2")), List.of()))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode()).isEqualTo(502));

        CountDownLatch errorLatch = new CountDownLatch(1);
        AtomicReference<Throwable> streamError = new AtomicReference<>();
        service.streamAnswer("sys", "q3", token -> {}, full -> {}, err -> {
            streamError.set(err);
            errorLatch.countDown();
        });
        assertThat(errorLatch.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(streamError.get()).isNotNull();

        assertThat(independentStub.requests()).isNotEmpty();
        assertThat(independentStub.requests())
                .allSatisfy(req -> assertThat(req.authorization()).isEqualTo("Bearer fake-dashscope-bad-key"));
        assertThat(siliconFlowStub.requests()).isEmpty();
    }

    @Test
    void modelCachesShouldSwitchCleanlyWhenEffectiveGatewayChanges() throws Exception {
        AiProperties props = new AiProperties();
        props.getSiliconflow().setBaseUrl(siliconFlowStub.baseUrl("/sf/v1"));
        props.getSiliconflow().setApiKey("fake-sf-key-v1");
        props.getSiliconflow().setChatModel("deepseek-ai/DeepSeek-V4.1-Flash");

        LlmChatService service = newService(props);

        // 1. 初始走硅基流动并填充同步/流式缓存
        assertThat(service.generateAnswer("sys", "q1")).isEqualTo("siliconflow-sync-ok");
        assertThat(invokeStreamAndAwait(service, "sys", "q1")).isEqualTo("siliconflow-chunk-1 siliconflow-chunk-2");
        assertThat(siliconFlowStub.requests()).hasSize(2);
        assertThat(independentStub.requests()).isEmpty();

        // 2. 切换至独立 Chat 网关与新模型名 -> 两个缓存均应失效重建并命中独立网关
        props.getLlm().setBaseUrl(independentStub.baseUrl("/compatible-mode/v1"));
        props.getLlm().setApiKey("fake-llm-key-v1");
        props.getSiliconflow().setChatModel("deepseek-v4.1-flash-1017");

        assertThat(service.generateAnswer("sys", "q2")).isEqualTo("independent-sync-ok");
        assertThat(invokeStreamAndAwait(service, "sys", "q2")).isEqualTo("independent-chunk-1 independent-chunk-2");
        assertThat(independentStub.requests()).hasSize(2);
        assertThat(independentStub.requests()).allSatisfy(req -> {
            assertThat(req.authorization()).isEqualTo("Bearer fake-llm-key-v1");
            assertThat(req.body().path("model").asText()).isEqualTo("deepseek-v4.1-flash-1017");
        });

        // 3. 仅轮换独立网关密钥 -> 两个缓存均应按新密钥重建
        props.getLlm().setApiKey("fake-llm-key-v2");
        assertThat(service.generateAnswer("sys", "q3")).isEqualTo("independent-sync-ok");
        assertThat(invokeStreamAndAwait(service, "sys", "q3")).isEqualTo("independent-chunk-1 independent-chunk-2");
        assertThat(independentStub.requests()).hasSize(4);
        assertThat(independentStub.requests().get(2).authorization()).isEqualTo("Bearer fake-llm-key-v2");
        assertThat(independentStub.requests().get(3).authorization()).isEqualTo("Bearer fake-llm-key-v2");

        // 4. 破坏为半配置 -> 不得复用旧缓存模型，直接 503 且零新请求
        props.getLlm().setApiKey("");
        int independentCountBefore = independentStub.requests().size();
        int sfCountBefore = siliconFlowStub.requests().size();
        assertThat(service.isApiKeyConfigured()).isFalse();
        assertAllPathsThrow503WithoutSecrets(service, "fake-sf-key-v1");
        assertThat(independentStub.requests()).hasSize(independentCountBefore);
        assertThat(siliconFlowStub.requests()).hasSize(sfCountBefore);

        // 5. 清空独立网关全部字段 -> 切回硅基流动网关
        props.getLlm().setBaseUrl("");
        assertThat(service.isApiKeyConfigured()).isTrue();
        assertThat(service.generateAnswer("sys", "q4")).isEqualTo("siliconflow-sync-ok");
        assertThat(invokeStreamAndAwait(service, "sys", "q4")).isEqualTo("siliconflow-chunk-1 siliconflow-chunk-2");
        assertThat(siliconFlowStub.requests()).hasSize(sfCountBefore + 2);
    }

    @Test
    void embeddingRerankAndQdrantShouldRemainIsolatedFromIndependentChatGateway() {
        AiProperties props = new AiProperties();
        props.getLlm().setBaseUrl(independentStub.baseUrl("/compatible-mode/v1"));
        props.getLlm().setApiKey("fake-dashscope-chat-only-key");
        props.getSiliconflow().setBaseUrl(siliconFlowStub.baseUrl("/sf/v1"));
        props.getSiliconflow().setApiKey("fake-sf-retrieval-key");
        props.getQdrant().setUrl("http://127.0.0.1:6335");
        props.getQdrant().setApiKey("fake-qdrant-key");
        props.getQdrant().setCollection("codepulse_code_chunks");

        AiConcurrencyGuard guard = new AiConcurrencyGuard(new CodePulseProperties());
        EmbeddingService embeddingService = new EmbeddingService(props, guard);
        SiliconFlowRerankService rerankService = new SiliconFlowRerankService(props, new OkHttpClient(), OBJECT_MAPPER);

        float[] vector = embeddingService.embedQuery("architecture retrieval query");
        assertThat(vector).containsExactly(0.1f, 0.2f, 0.3f);

        RetrievedCodeCandidate candidate = RetrievedCodeCandidate.builder()
                .pointId("p-1")
                .repoId(1L)
                .commitSha("abc123")
                .filePath("src/main/java/Demo.java")
                .language("java")
                .symbolType("METHOD")
                .symbolName("demo")
                .startLine(1)
                .endLine(10)
                .content("void demo() {}")
                .rrfScore(0.5d)
                .build();
        List<RetrievedCodeCandidate> ranked = rerankService.rerank("demo query", List.of(candidate), 1);
        assertThat(ranked).hasSize(1);
        assertThat(ranked.get(0).getRerankScore()).isEqualTo(0.91d);

        // Embedding 与 Rerank 必须全部命中硅基流动，独立 Chat 网关 0 请求，Qdrant 配置保持不变
        assertThat(independentStub.requests()).isEmpty();
        assertThat(siliconFlowStub.requests()).hasSize(2);

        CapturedRequest embedReq = siliconFlowStub.requests().get(0);
        assertThat(embedReq.path()).isEqualTo("/sf/v1/embeddings");
        assertThat(embedReq.authorization()).isEqualTo("Bearer fake-sf-retrieval-key");
        assertThat(embedReq.body().path("model").asText()).isEqualTo("BAAI/bge-m3");

        CapturedRequest rerankReq = siliconFlowStub.requests().get(1);
        assertThat(rerankReq.path()).isEqualTo("/sf/v1/rerank");
        assertThat(rerankReq.authorization()).isEqualTo("Bearer fake-sf-retrieval-key");
        assertThat(rerankReq.body().path("model").asText()).isEqualTo("BAAI/bge-reranker-v2-m3");

        assertThat(props.getQdrant().getUrl()).isEqualTo("http://127.0.0.1:6335");
        assertThat(props.getQdrant().getApiKey()).isEqualTo("fake-qdrant-key");
        assertThat(props.getQdrant().getCollection()).isEqualTo("codepulse_code_chunks");
    }

    @Test
    void secretsShouldBeExcludedFromToStringAndApplicationDevYamlShouldBindWithoutDotEnv() throws Exception {
        AiProperties props = new AiProperties();
        props.getLlm().setBaseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1");
        props.getLlm().setApiKey("secret-llm-token-999");
        props.getSiliconflow().setApiKey("secret-sf-token-888");
        props.getQdrant().setApiKey("secret-qdrant-token-777");

        String combinedToString = props + "|" + props.getLlm() + "|" + props.getSiliconflow() + "|" + props.getQdrant();
        assertThat(combinedToString)
                .doesNotContain("secret-llm-token-999")
                .doesNotContain("secret-sf-token-888")
                .doesNotContain("secret-qdrant-token-777");

        // 纯内存加载 application-dev.yml（零 .env、零宿主环境变量）核对属性绑定与默认值
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> yamlSources = loader.load("application-dev", new ClassPathResource("application-dev.yml"));

        AbstractEnvironment envWithLlm = new AbstractEnvironment() {
            @Override
            protected void customizePropertySources(MutablePropertySources propertySources) {
                propertySources.addLast(new MapPropertySource("fake-vars", Map.of(
                        "LLM_BASE_URL", "https://dashscope.aliyuncs.com/compatible-mode/v1",
                        "LLM_API_KEY", "fake-yaml-llm-key",
                        "LLM_CHAT_MODEL", "deepseek-v4.1-flash-1017",
                        "SILICONFLOW_API_KEY", "fake-yaml-sf-key"
                )));
                yamlSources.forEach(propertySources::addLast);
            }
        };
        AiProperties bound = Binder.get(envWithLlm).bind("ai", AiProperties.class).get();
        assertThat(bound.getLlm().getBaseUrl()).isEqualTo("https://dashscope.aliyuncs.com/compatible-mode/v1");
        assertThat(bound.getLlm().getApiKey()).isEqualTo("fake-yaml-llm-key");
        assertThat(bound.getSiliconflow().getChatModel()).isEqualTo("deepseek-v4.1-flash-1017");
        assertThat(bound.getSiliconflow().getBaseUrl()).isEqualTo("https://api.siliconflow.cn/v1");
        assertThat(bound.getSiliconflow().getApiKey()).isEqualTo("fake-yaml-sf-key");
        assertThat(bound.getSiliconflow().isReturnThinking()).isTrue();
        assertThat(bound.getSiliconflow().isSendThinking()).isTrue();
        assertThat(bound.getSiliconflow().getStreamEnableThinking()).isFalse();

        // 空环境变量下核验默认不加载 .env 且默认模型/思考参数不变
        AbstractEnvironment emptyEnv = new AbstractEnvironment() {
            @Override
            protected void customizePropertySources(MutablePropertySources propertySources) {
                yamlSources.forEach(propertySources::addLast);
            }
        };
        AiProperties defaultBound = Binder.get(emptyEnv).bind("ai", AiProperties.class).get();
        assertThat(defaultBound.getLlm().getBaseUrl()).isEmpty();
        assertThat(defaultBound.getLlm().getApiKey()).isEmpty();
        assertThat(defaultBound.getSiliconflow().getApiKey()).isEmpty();
        assertThat(defaultBound.getSiliconflow().getBaseUrl()).isEqualTo("https://api.siliconflow.cn/v1");
        assertThat(defaultBound.getSiliconflow().getChatModel()).isEqualTo("deepseek-ai/DeepSeek-V4.1-Flash");
    }

    private LlmChatService newService(AiProperties props) {
        return new LlmChatService(props, new AiConcurrencyGuard(new CodePulseProperties()));
    }

    private void assertAllPathsThrow503WithoutSecrets(LlmChatService service, String forbiddenSecret) {
        assertThatThrownBy(() -> service.generateAnswer("sys", "hi"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException be = (BusinessException) ex;
                    assertThat(be.getCode()).isEqualTo(503);
                    assertThat(be.getMessage()).doesNotContain(forbiddenSecret);
                });

        assertThatThrownBy(() -> service.chatWithTools(
                List.of(SystemMessage.from("sys"), UserMessage.from("hi")), List.of()))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException be = (BusinessException) ex;
                    assertThat(be.getCode()).isEqualTo(503);
                    assertThat(be.getMessage()).doesNotContain(forbiddenSecret);
                });

        assertThatThrownBy(() -> service.streamAnswer("sys", "hi", t -> {}, c -> {}, e -> {}))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException be = (BusinessException) ex;
                    assertThat(be.getCode()).isEqualTo(503);
                    assertThat(be.getMessage()).doesNotContain(forbiddenSecret);
                });
    }

    private String invokeStreamAndAwait(LlmChatService service, String sys, String user) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        StringBuilder tokens = new StringBuilder();
        AtomicReference<String> completed = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();

        service.streamAnswer(
                sys,
                user,
                tokens::append,
                full -> {
                    completed.set(full);
                    latch.countDown();
                },
                err -> {
                    error.set(err);
                    latch.countDown();
                }
        );

        assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(error.get()).isNull();
        assertThat(tokens.toString()).isEqualTo(completed.get());
        return completed.get();
    }

    /**
     * 捕获到的本地 HTTP 请求快照。
     */
    private record CapturedRequest(String path, String authorization, JsonNode body) {
    }

    /**
     * 轻量本地 OpenAI 兼容网关桩（支持 Chat 同步、Tool Calling、SSE 流式、Embeddings 与 Rerank）。
     */
    private static final class GatewayStub implements AutoCloseable {

        private final String label;
        private final HttpServer server;
        private final List<CapturedRequest> requests = new CopyOnWriteArrayList<>();
        private final AtomicInteger forcedStatusCode = new AtomicInteger(0);

        private GatewayStub(String label) throws IOException {
            this.label = label;
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.server.createContext("/", this::handle);
            this.server.start();
        }

        private String baseUrl(String prefix) {
            return "http://127.0.0.1:" + server.getAddress().getPort() + prefix;
        }

        private List<CapturedRequest> requests() {
            return requests;
        }

        private void setForcedStatusCode(int statusCode) {
            this.forcedStatusCode.set(statusCode);
        }

        private void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            String rawBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode jsonBody = rawBody.isBlank() ? OBJECT_MAPPER.createObjectNode() : OBJECT_MAPPER.readTree(rawBody);
            requests.add(new CapturedRequest(path, auth, jsonBody));

            int forced = forcedStatusCode.get();
            if (forced > 0) {
                writeResponse(exchange, forced, "application/json; charset=utf-8",
                        "{\"error\":{\"message\":\"forced error " + forced + "\"}}");
                return;
            }

            if (path.endsWith("/embeddings")) {
                String model = jsonBody.path("model").asText("BAAI/bge-m3");
                String resp = """
                        {
                          "object": "list",
                          "data": [
                            {"object": "embedding", "index": 0, "embedding": [0.1, 0.2, 0.3]}
                          ],
                          "model": "%s",
                          "usage": {"prompt_tokens": 3, "total_tokens": 3}
                        }
                        """.formatted(model);
                writeResponse(exchange, 200, "application/json; charset=utf-8", resp);
                return;
            }

            if (path.endsWith("/rerank")) {
                writeResponse(exchange, 200, "application/json; charset=utf-8",
                        "{\"results\":[{\"index\":0,\"relevance_score\":0.91}]}");
                return;
            }

            String model = jsonBody.path("model").asText("unknown");
            boolean stream = jsonBody.path("stream").asBoolean(false);
            if (stream) {
                String sse = "data: {\"id\":\"chatcmpl-s1\",\"object\":\"chat.completion.chunk\",\"created\":1700000000,"
                        + "\"model\":\"" + model + "\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\","
                        + "\"content\":\"" + label + "-chunk-1 \"},\"finish_reason\":null}]}\n\n"
                        + "data: {\"id\":\"chatcmpl-s1\",\"object\":\"chat.completion.chunk\",\"created\":1700000000,"
                        + "\"model\":\"" + model + "\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\""
                        + label + "-chunk-2\"},\"finish_reason\":null}]}\n\n"
                        + "data: {\"id\":\"chatcmpl-s1\",\"object\":\"chat.completion.chunk\",\"created\":1700000000,"
                        + "\"model\":\"" + model + "\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n";
                writeResponse(exchange, 200, "text/event-stream; charset=utf-8", sse);
                return;
            }

            JsonNode tools = jsonBody.path("tools");
            if (tools.isArray() && !tools.isEmpty()) {
                String toolName = tools.get(0).path("function").path("name").asText("lookup_method_callers");
                String resp = """
                        {
                          "id": "chatcmpl-t1",
                          "object": "chat.completion",
                          "created": 1700000000,
                          "model": "%s",
                          "choices": [
                            {
                              "index": 0,
                              "message": {
                                "role": "assistant",
                                "content": null,
                                "tool_calls": [
                                  {
                                    "id": "call_1",
                                    "type": "function",
                                    "function": {
                                      "name": "%s",
                                      "arguments": "{\\"symbol\\":\\"Demo\\"}"
                                    }
                                  }
                                ]
                              },
                              "finish_reason": "tool_calls"
                            }
                          ],
                          "usage": {"prompt_tokens": 10, "completion_tokens": 6, "total_tokens": 16}
                        }
                        """.formatted(model, toolName);
                writeResponse(exchange, 200, "application/json; charset=utf-8", resp);
                return;
            }

            String resp = """
                    {
                      "id": "chatcmpl-1",
                      "object": "chat.completion",
                      "created": 1700000000,
                      "model": "%s",
                      "choices": [
                        {
                          "index": 0,
                          "message": {
                            "role": "assistant",
                            "content": "%s-sync-ok"
                          },
                          "finish_reason": "stop"
                        }
                      ],
                      "usage": {"prompt_tokens": 8, "completion_tokens": 4, "total_tokens": 12}
                    }
                    """.formatted(model, label);
            writeResponse(exchange, 200, "application/json; charset=utf-8", resp);
        }

        private void writeResponse(HttpExchange exchange, int status, String contentType, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}

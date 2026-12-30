package com.codepulse.service.qa;

import com.codepulse.config.AiProperties;
import com.codepulse.exception.BusinessException;
import com.codepulse.service.security.AiConcurrencyGuard;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 基于 LangChain4j（OpenAI 兼容协议）的对话与流式推理服务。
 * <p>
 * 统一遵循懒加载与 Fail-Closed 原则，支持可选独立 Chat 网关（{@code LLM_BASE_URL} + {@code LLM_API_KEY} 成对生效；
 * 二者均留空时回退至 {@code SILICONFLOW_BASE_URL} + {@code SILICONFLOW_API_KEY}；仅配单项时懒校验返回 503 且不发请求）：
 * <ul>
 *     <li>主推理模型（默认 {@code deepseek-ai/DeepSeek-V4.1-Flash}）：用于 PR 四维度深度审查与多步 Tool Calling Agent，默认开启 {@code returnThinking/sendThinking} 透传 {@code reasoning_content}；</li>
 *     <li>流式主推理模型（{@link OpenAiStreamingChatModel}）：用于架构问答 SSE 逐 Token 推送，默认关闭思考链（{@code streamEnableThinking=false}）以降低首字延迟（TTFT）。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LlmChatService {

    private static final int MAX_ATTEMPTS = 2;

    private final AiProperties aiProperties;
    private final AiConcurrencyGuard concurrencyGuard;

    private volatile ChatModel cachedChatModel;
    private volatile String cachedChatFingerprint;

    private volatile StreamingChatModel cachedStreamingModel;
    private volatile String cachedStreamingFingerprint;

    /**
     * 判断当前是否已配置完整有效的 Chat 网关地址与密钥。
     * <p>
     * 独立网关 {@code LLM_BASE_URL} 与 {@code LLM_API_KEY} 须同时非空方为有效；
     * 若仅配置其中一项将视为未就绪并返回 {@code false}；二者均留空时回退校验硅基流动配置。
     *
     * @return {@code true} 表示已具备完整有效的 Chat 网关配置
     */
    public boolean isApiKeyConfigured() {
        return evaluateEffectiveGateway().gateway() != null;
    }

    /**
     * 获取当前配置的主推理模型名称。
     *
     * @return 去除首尾空白后的主推理模型名
     */
    public String getChatModelName() {
        AiProperties.SiliconFlow sf = aiProperties.getSiliconflow();
        return trimToEmpty(sf != null ? sf.getChatModel() : null);
    }

    /**
     * 使用主推理模型执行指令与数据分离的同步对话生成。
     *
     * @param systemPrompt 系统指令（高信任级别边界约束）
     * @param userPrompt   用户问题与经过边界标签包裹的代码证据数据
     * @return 模型生成的回答正文
     */
    public String generateAnswer(String systemPrompt, String userPrompt) {
        return invokeSyncModel(getOrCreateChatModel(), systemPrompt, userPrompt, MAX_ATTEMPTS, "主推理模型");
    }

    /**
     * 使用主推理模型执行支持 LangChain4j Function / Tool Calling 的多轮对话单步推理。
     *
     * @param messages 完整多轮上下文消息（含 SystemMessage、UserMessage、AiMessage 与 ToolExecutionResultMessage）
     * @param tools    提供给模型自主调用的只读工具规格清单（为空时不附加工具）
     * @return 模型返回的 {@link AiMessage}（可能包含 {@code toolExecutionRequests} 或最终文本回答）
     */
    public AiMessage chatWithTools(List<ChatMessage> messages, List<ToolSpecification> tools) {
        ChatModel model = getOrCreateChatModel();
        ChatRequest.Builder reqBuilder = ChatRequest.builder().messages(messages);
        if (tools != null && !tools.isEmpty()) {
            reqBuilder.toolSpecifications(tools);
        }
        ChatRequest chatRequest = reqBuilder.build();
        try (AiConcurrencyGuard.Permit ignored = concurrencyGuard.acquireLlmPermit()) {
            RuntimeException lastError = null;
            for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
                try {
                    ChatResponse response = model.chat(chatRequest);
                    if (response == null || response.aiMessage() == null) {
                        throw new IllegalStateException("主推理模型 Tool Calling 响应为空");
                    }
                    return response.aiMessage();
                } catch (RuntimeException ex) {
                    lastError = ex;
                    log.warn("调用主推理模型 Tool Calling 失败 (attempt {}/{}): {}", attempt, MAX_ATTEMPTS, ex.getMessage());
                    if (attempt < MAX_ATTEMPTS) {
                        sleepQuietly(800L * attempt);
                    }
                }
            }
            throw new BusinessException(502, "调用主推理模型 Tool Calling 失败: "
                    + (lastError != null && lastError.getMessage() != null ? lastError.getMessage() : "未知网络错误"));
        }
    }

    /**
     * 使用 {@link OpenAiStreamingChatModel} 执行流式对话生成，实时回调每个增量 Token 以降低 TTFT。
     * <p>
     * 严格受 {@link AiConcurrencyGuard#acquireLlmPermit()} 并发信号量保护，流结束、出错或提交异常时均幂等释放许可。
     *
     * @param systemPrompt 系统指令
     * @param userPrompt   用户问题与代码证据
     * @param onToken      每次收到增量文本片段时触发的回调
     * @param onComplete   完整流结束时触发的回调（传入聚合后的完整回答正文）
     * @param onError      流式异常时触发的回调
     * @return 许可释放句柄（供外层 SSE 超时或取消时额外触发幂等释放）
     */
    public AiConcurrencyGuard.Permit streamAnswer(String systemPrompt,
                                                  String userPrompt,
                                                  Consumer<String> onToken,
                                                  Consumer<String> onComplete,
                                                  Consumer<Throwable> onError) {
        StreamingChatModel model = getOrCreateStreamingChatModel();
        AiConcurrencyGuard.Permit permit = concurrencyGuard.acquireLlmPermit();
        List<ChatMessage> messages = List.of(
                SystemMessage.from(systemPrompt),
                UserMessage.from(userPrompt)
        );
        StringBuilder fullBuffer = new StringBuilder();
        try {
            model.chat(messages, new StreamingChatResponseHandler() {
                @Override
                public void onPartialResponse(String partialResponse) {
                    if (partialResponse != null && !partialResponse.isEmpty()) {
                        fullBuffer.append(partialResponse);
                        if (onToken != null) {
                            onToken.accept(partialResponse);
                        }
                    }
                }

                @Override
                public void onCompleteResponse(ChatResponse completeResponse) {
                    permit.close();
                    String finalText = fullBuffer.toString();
                    if (finalText.isBlank()
                            && completeResponse != null
                            && completeResponse.aiMessage() != null
                            && completeResponse.aiMessage().text() != null) {
                        finalText = completeResponse.aiMessage().text();
                    }
                    if (onComplete != null) {
                        onComplete.accept(finalText);
                    }
                }

                @Override
                public void onError(Throwable error) {
                    permit.close();
                    log.warn("流式主推理模型调用异常: {}", error != null ? error.getMessage() : "unknown");
                    if (onError != null) {
                        onError.accept(error);
                    }
                }
            });
            return permit;
        } catch (Throwable ex) {
            permit.close();
            throw ex;
        }
    }

    private String invokeSyncModel(ChatModel model,
                                   String systemPrompt,
                                   String userPrompt,
                                   int maxAttempts,
                                   String modelLabel) {
        List<ChatMessage> messages = List.of(
                SystemMessage.from(systemPrompt),
                UserMessage.from(userPrompt)
        );
        try (AiConcurrencyGuard.Permit ignored = concurrencyGuard.acquireLlmPermit()) {
            RuntimeException lastError = null;
            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                try {
                    ChatResponse response = model.chat(messages);
                    if (response == null || response.aiMessage() == null || response.aiMessage().text() == null) {
                        throw new IllegalStateException(modelLabel + "返回内容为空");
                    }
                    return response.aiMessage().text();
                } catch (RuntimeException ex) {
                    lastError = ex;
                    log.warn("调用{}失败 (attempt {}/{}): {}", modelLabel, attempt, maxAttempts, ex.getMessage());
                    if (attempt < maxAttempts) {
                        sleepQuietly(800L * attempt);
                    }
                }
            }
            throw new BusinessException(502, "调用" + modelLabel + "生成回答失败: "
                    + (lastError != null && lastError.getMessage() != null ? lastError.getMessage() : "未知网络错误"));
        }
    }

    private ChatModel getOrCreateChatModel() {
        EffectiveChatGateway gateway = requireEffectiveGateway();
        AiProperties.SiliconFlow sf = aiProperties.getSiliconflow();
        String chatModel = getChatModelName();
        Map<String, Object> customParameters = buildCustomParameters(sf.getEnableThinking(), sf.getThinkingBudget());
        String fingerprint = buildModelFingerprint(
                gateway, chatModel, sf.getTimeoutSeconds(), sf.isReturnThinking(), sf.isSendThinking(), customParameters);
        if (cachedChatModel != null && fingerprint.equals(cachedChatFingerprint)) {
            return cachedChatModel;
        }
        synchronized (this) {
            if (cachedChatModel != null && fingerprint.equals(cachedChatFingerprint)) {
                return cachedChatModel;
            }
            OpenAiChatModel.OpenAiChatModelBuilder builder = OpenAiChatModel.builder()
                    .baseUrl(gateway.baseUrl())
                    .apiKey(gateway.apiKey())
                    .modelName(chatModel)
                    .temperature(0.0d)
                    .timeout(Duration.ofSeconds(Math.max(30L, sf.getTimeoutSeconds())))
                    .maxRetries(1)
                    .returnThinking(sf.isReturnThinking())
                    .sendThinking(sf.isSendThinking());
            if (!customParameters.isEmpty()) {
                builder.customParameters(customParameters);
            }
            cachedChatModel = builder.build();
            cachedChatFingerprint = fingerprint;
            return cachedChatModel;
        }
    }

    private StreamingChatModel getOrCreateStreamingChatModel() {
        EffectiveChatGateway gateway = requireEffectiveGateway();
        AiProperties.SiliconFlow sf = aiProperties.getSiliconflow();
        String chatModel = getChatModelName();
        Boolean effectiveStreamThinking = sf.getStreamEnableThinking() != null
                ? sf.getStreamEnableThinking()
                : sf.getEnableThinking();
        Map<String, Object> customParameters = buildCustomParameters(effectiveStreamThinking, sf.getThinkingBudget());
        String fingerprint = buildModelFingerprint(
                gateway, chatModel, sf.getTimeoutSeconds(), sf.isReturnThinking(), sf.isSendThinking(), customParameters);
        if (cachedStreamingModel != null && fingerprint.equals(cachedStreamingFingerprint)) {
            return cachedStreamingModel;
        }
        synchronized (this) {
            if (cachedStreamingModel != null && fingerprint.equals(cachedStreamingFingerprint)) {
                return cachedStreamingModel;
            }
            OpenAiStreamingChatModel.OpenAiStreamingChatModelBuilder builder = OpenAiStreamingChatModel.builder()
                    .baseUrl(gateway.baseUrl())
                    .apiKey(gateway.apiKey())
                    .modelName(chatModel)
                    .temperature(0.1d)
                    .timeout(Duration.ofSeconds(Math.max(30L, sf.getTimeoutSeconds())))
                    .returnThinking(sf.isReturnThinking())
                    .sendThinking(sf.isSendThinking());
            if (!customParameters.isEmpty()) {
                builder.customParameters(customParameters);
            }
            cachedStreamingModel = builder.build();
            cachedStreamingFingerprint = fingerprint;
            return cachedStreamingModel;
        }
    }

    /**
     * 构造 OpenAI 兼容网关混合思考扩展请求参数（未显式配置时不注入多余字段，保持对所有 OpenAI 兼容模型零侵入）。
     *
     * @param enableThinking 是否显式开关思考模式
     * @param thinkingBudget 思考 Token 预算上限
     * @return 不可变扩展参数表（可能为空）
     */
    static Map<String, Object> buildCustomParameters(Boolean enableThinking, Integer thinkingBudget) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (enableThinking != null) {
            params.put("enable_thinking", enableThinking);
        }
        if (thinkingBudget != null && thinkingBudget > 0 && !Boolean.FALSE.equals(enableThinking)) {
            params.put("thinking_budget", thinkingBudget);
        }
        return params.isEmpty() ? Map.of() : Map.copyOf(params);
    }

    private String buildModelFingerprint(EffectiveChatGateway gateway,
                                         String chatModel,
                                         long timeoutSeconds,
                                         boolean returnThinking,
                                         boolean sendThinking,
                                         Map<String, Object> customParameters) {
        return gateway.baseUrl()
                + "|" + chatModel
                + "|" + timeoutSeconds
                + "|" + returnThinking
                + "|" + sendThinking
                + "|" + customParameters
                + "|" + sha256Hex(gateway.apiKey());
    }

    private EffectiveChatGateway requireEffectiveGateway() {
        GatewayResolution resolution = evaluateEffectiveGateway();
        if (resolution.gateway() == null) {
            throw new BusinessException(503, resolution.errorMessage());
        }
        return resolution.gateway();
    }

    private GatewayResolution evaluateEffectiveGateway() {
        AiProperties.Llm llm = aiProperties.getLlm();
        AiProperties.SiliconFlow sf = aiProperties.getSiliconflow();

        String llmBaseUrl = trimToEmpty(llm != null ? llm.getBaseUrl() : null);
        String llmApiKey = trimToEmpty(llm != null ? llm.getApiKey() : null);
        boolean hasLlmBaseUrl = !llmBaseUrl.isEmpty();
        boolean hasLlmApiKey = !llmApiKey.isEmpty();

        if (hasLlmBaseUrl && hasLlmApiKey) {
            return GatewayResolution.valid(new EffectiveChatGateway(llmBaseUrl, llmApiKey));
        }
        if (hasLlmBaseUrl) {
            return GatewayResolution.invalid(
                    "已配置独立 Chat 网关 LLM_BASE_URL，但缺少配套的 LLM_API_KEY；独立网关须成对配置，已拒绝发起请求");
        }
        if (hasLlmApiKey) {
            return GatewayResolution.invalid(
                    "已配置独立 Chat 网关 LLM_API_KEY，但缺少配套的 LLM_BASE_URL；独立网关须成对配置，已拒绝发起请求");
        }

        String sfBaseUrl = trimToEmpty(sf != null ? sf.getBaseUrl() : null);
        String sfApiKey = trimToEmpty(sf != null ? sf.getApiKey() : null);
        if (sfApiKey.isEmpty()) {
            return GatewayResolution.invalid(
                    "未配置有效模型密钥（LLM_BASE_URL + LLM_API_KEY 或 SILICONFLOW_API_KEY），无法调用大模型生成回答");
        }
        if (sfBaseUrl.isEmpty()) {
            return GatewayResolution.invalid(
                    "未配置有效模型网关地址（LLM_BASE_URL 或 SILICONFLOW_BASE_URL），无法调用大模型生成回答");
        }
        return GatewayResolution.valid(new EffectiveChatGateway(sfBaseUrl, sfApiKey));
    }

    private static String trimToEmpty(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JDK 缺少 SHA-256 算法", ex);
        }
    }

    /**
     * 解析后的有效 Chat 网关配置载体（覆写 {@link #toString()} 脱敏密钥以防日志泄漏）。
     */
    private record EffectiveChatGateway(String baseUrl, String apiKey) {

        @Override
        public String toString() {
            return "EffectiveChatGateway{baseUrl='" + baseUrl + "', apiKey='***'}";
        }
    }

    /**
     * 网关配置求值结果（成功返回有效网关，失败返回 503 提示信息）。
     */
    private record GatewayResolution(EffectiveChatGateway gateway, String errorMessage) {

        private static GatewayResolution valid(EffectiveChatGateway gateway) {
            return new GatewayResolution(gateway, null);
        }

        private static GatewayResolution invalid(String errorMessage) {
            return new GatewayResolution(null, errorMessage);
        }
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}

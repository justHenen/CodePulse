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

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 基于 LangChain4j（硅基流动 OpenAI 兼容协议）的对话与流式推理服务。
 * <p>
 * 统一遵循懒加载与 Fail-Closed 原则（未配 {@code SILICONFLOW_API_KEY} 返回 503）：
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
     * 判断当前是否已配置非空硅基流动 API Key。
     *
     * @return {@code true} 表示已配置
     */
    public boolean isApiKeyConfigured() {
        String key = aiProperties.getSiliconflow().getApiKey();
        return key != null && !key.isBlank();
    }

    /**
     * 获取当前配置的主推理模型名称。
     *
     * @return 主推理模型名
     */
    public String getChatModelName() {
        return aiProperties.getSiliconflow().getChatModel();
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
                    log.warn("调用硅基流动{}失败 (attempt {}/{}): {}", modelLabel, attempt, maxAttempts, ex.getMessage());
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
        AiProperties.SiliconFlow sf = aiProperties.getSiliconflow();
        String apiKey = requireApiKey();
        Map<String, Object> customParameters = buildCustomParameters(sf.getEnableThinking(), sf.getThinkingBudget());
        String fingerprint = buildModelFingerprint(sf, apiKey, sf.isReturnThinking(), sf.isSendThinking(), customParameters);
        if (cachedChatModel != null && fingerprint.equals(cachedChatFingerprint)) {
            return cachedChatModel;
        }
        synchronized (this) {
            if (cachedChatModel != null && fingerprint.equals(cachedChatFingerprint)) {
                return cachedChatModel;
            }
            OpenAiChatModel.OpenAiChatModelBuilder builder = OpenAiChatModel.builder()
                    .baseUrl(sf.getBaseUrl())
                    .apiKey(apiKey)
                    .modelName(sf.getChatModel())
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
        AiProperties.SiliconFlow sf = aiProperties.getSiliconflow();
        String apiKey = requireApiKey();
        Boolean effectiveStreamThinking = sf.getStreamEnableThinking() != null
                ? sf.getStreamEnableThinking()
                : sf.getEnableThinking();
        Map<String, Object> customParameters = buildCustomParameters(effectiveStreamThinking, sf.getThinkingBudget());
        String fingerprint = buildModelFingerprint(sf, apiKey, sf.isReturnThinking(), sf.isSendThinking(), customParameters);
        if (cachedStreamingModel != null && fingerprint.equals(cachedStreamingFingerprint)) {
            return cachedStreamingModel;
        }
        synchronized (this) {
            if (cachedStreamingModel != null && fingerprint.equals(cachedStreamingFingerprint)) {
                return cachedStreamingModel;
            }
            OpenAiStreamingChatModel.OpenAiStreamingChatModelBuilder builder = OpenAiStreamingChatModel.builder()
                    .baseUrl(sf.getBaseUrl())
                    .apiKey(apiKey)
                    .modelName(sf.getChatModel())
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
     * 构造硅基流动混合思考扩展请求参数（未显式配置时不注入多余字段，保持对所有 OpenAI 兼容模型零侵入）。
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

    private String buildModelFingerprint(AiProperties.SiliconFlow sf,
                                         String apiKey,
                                         boolean returnThinking,
                                         boolean sendThinking,
                                         Map<String, Object> customParameters) {
        return sf.getBaseUrl()
                + "|" + sf.getChatModel()
                + "|" + sf.getTimeoutSeconds()
                + "|" + returnThinking
                + "|" + sendThinking
                + "|" + customParameters
                + "|" + apiKey.hashCode();
    }

    private String requireApiKey() {
        String apiKey = aiProperties.getSiliconflow().getApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            throw new BusinessException(503, "未配置硅基流动 SILICONFLOW_API_KEY，无法调用大模型生成回答");
        }
        return apiKey.trim();
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}

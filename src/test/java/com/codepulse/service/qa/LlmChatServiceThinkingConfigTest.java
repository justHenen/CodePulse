package com.codepulse.service.qa;

import com.codepulse.config.AiProperties;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link LlmChatService} 混合思考模型（如 DeepSeek-V4.1-Flash）参数配置单测。
 */
class LlmChatServiceThinkingConfigTest {

    @Test
    void defaultsShouldEnableThinkingRoundTripAndDisableStreamThinkingForLowTtft() {
        AiProperties.SiliconFlow sf = new AiProperties.SiliconFlow();
        assertThat(sf.getChatModel()).isEqualTo("deepseek-ai/DeepSeek-V4.1-Flash");
        assertThat(sf.isReturnThinking()).isTrue();
        assertThat(sf.isSendThinking()).isTrue();
        assertThat(sf.getEnableThinking()).isNull();
        assertThat(sf.getThinkingBudget()).isNull();
        assertThat(sf.getStreamEnableThinking()).isFalse();

        assertThat(LlmChatService.buildCustomParameters(sf.getEnableThinking(), sf.getThinkingBudget()))
                .isEmpty();
        assertThat(LlmChatService.buildCustomParameters(sf.getStreamEnableThinking(), sf.getThinkingBudget()))
                .containsEntry("enable_thinking", false)
                .hasSize(1);
    }

    @Test
    void buildCustomParametersShouldRespectEnableThinkingAndBudget() {
        Map<String, Object> enabled = LlmChatService.buildCustomParameters(true, 4096);
        assertThat(enabled)
                .containsEntry("enable_thinking", true)
                .containsEntry("thinking_budget", 4096);

        Map<String, Object> disabled = LlmChatService.buildCustomParameters(false, 4096);
        assertThat(disabled)
                .containsEntry("enable_thinking", false)
                .doesNotContainKey("thinking_budget");

        Map<String, Object> budgetOnly = LlmChatService.buildCustomParameters(null, 2048);
        assertThat(budgetOnly)
                .containsEntry("thinking_budget", 2048)
                .doesNotContainKey("enable_thinking");

        assertThat(LlmChatService.buildCustomParameters(null, 0)).isEmpty();
    }
}

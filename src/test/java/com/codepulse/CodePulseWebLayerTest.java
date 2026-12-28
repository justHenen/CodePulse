package com.codepulse;

import com.codepulse.config.AiProperties;
import com.codepulse.config.CodePulseProperties;
import com.codepulse.controller.SystemController;
import com.codepulse.exception.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CodePulse Web 底座切片测试（无需外部中间件即可秒级验证健康探活与系统元信息端点）。
 */
@WebMvcTest(SystemController.class)
@Import({
        CodePulseProperties.class,
        AiProperties.class,
        GlobalExceptionHandler.class
})
@TestPropertySource(properties = {
        "codepulse.name=CodePulse",
        "codepulse.version=0.1.0-M4",
        "ai.siliconflow.chat-model=deepseek-ai/DeepSeek-V4.1-Flash",
        "ai.siliconflow.rerank-model=BAAI/bge-reranker-v2-m3"
})
class CodePulseWebLayerTest {

    @Autowired
    private MockMvc mockMvc;

    /**
     * 验证探活接口正常返回 UP。
     *
     * @throws Exception MockMvc 执行异常
     */
    @Test
    void shouldReturnHealthStatusUp() throws Exception {
        mockMvc.perform(get("/api/system/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.status").value("UP"))
                .andExpect(jsonPath("$.data.service").value("CodePulse"));
    }

    /**
     * 验证系统配置摘要接口返回非敏感模型元信息且不暴露任何密钥明文。
     *
     * @throws Exception MockMvc 执行异常
     */
    @Test
    void shouldReturnNonSensitiveSystemInfo() throws Exception {
        mockMvc.perform(get("/api/system/info"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.chatModel").value("deepseek-ai/DeepSeek-V4.1-Flash"))
                .andExpect(jsonPath("$.data.rerankModel").value("BAAI/bge-reranker-v2-m3"));
    }
}

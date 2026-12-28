package com.codepulse;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.controller.QaController;
import com.codepulse.exception.GlobalExceptionHandler;
import com.codepulse.service.qa.ArchitectureQaService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 混合检索与 SSE 流式架构问答 REST 控制器切片测试。
 */
@WebMvcTest(QaController.class)
@Import({
        CodePulseProperties.class,
        GlobalExceptionHandler.class
})
@TestPropertySource(properties = {
        "codepulse.name=CodePulse",
        "codepulse.version=0.1.0-M4"
})
class QaControllerWebTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ArchitectureQaService architectureQaService;

    @Test
    void shouldValidateRequestParametersAndStartSseStream() throws Exception {
        mockMvc.perform(post("/api/qa/ask/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON)
                        .content("{\"repoId\":1,\"question\":\"\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400));

        SseEmitter emitter = new SseEmitter(1000L);
        emitter.complete();
        when(architectureQaService.askStream(any())).thenReturn(emitter);

        mockMvc.perform(post("/api/qa/ask/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .content("{\"repoId\":1,\"question\":\"防 SSRF 校验如何实现？\"}"))
                .andExpect(request().asyncStarted());
    }
}

package com.codepulse;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.controller.TraceController;
import com.codepulse.dto.PipelineTraceVO;
import com.codepulse.dto.TraceSummaryVO;
import com.codepulse.exception.GlobalExceptionHandler;
import com.codepulse.service.trace.PipelineTraceService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 全链路异步 Trace 控制器切片测试。
 */
@WebMvcTest(TraceController.class)
@Import({
        CodePulseProperties.class,
        GlobalExceptionHandler.class
})
@TestPropertySource(properties = {
        "codepulse.name=CodePulse",
        "codepulse.version=0.1.0-M4"
})
class TraceAndEvalControllerWebTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private PipelineTraceService pipelineTraceService;

    @Test
    void shouldReturnTraceSummaryAndRecentList() throws Exception {
        when(pipelineTraceService.getSummary()).thenReturn(TraceSummaryVO.builder()
                .totalRequests(10)
                .avgTtftMs(320L)
                .sceneCounts(Map.of("QA_STREAM", 7L, "PR_REVIEW", 3L))
                .build());
        when(pipelineTraceService.listRecentTraces(null, null, 30)).thenReturn(List.of(
                PipelineTraceVO.builder().traceId("tr-1").scene("QA_STREAM").ttftMs(35L).build()
        ));

        mockMvc.perform(get("/api/traces/summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalRequests").value(10))
                .andExpect(jsonPath("$.data.avgTtftMs").value(320));

        mockMvc.perform(get("/api/traces"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].traceId").value("tr-1"));
    }
}

package com.codepulse;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.controller.PrReviewController;
import com.codepulse.dto.PrReviewDetailVO;
import com.codepulse.dto.PrReviewSummaryVO;
import com.codepulse.exception.GlobalExceptionHandler;
import com.codepulse.service.review.PrReviewService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * GitHub PR 异步智能 Code Review REST 控制器切片测试（202 Accepted 受理、SSE 进度订阅与 Markdown 报告下载）。
 */
@WebMvcTest(PrReviewController.class)
@Import({
        CodePulseProperties.class,
        GlobalExceptionHandler.class
})
@TestPropertySource(properties = {
        "codepulse.name=CodePulse",
        "codepulse.version=0.1.0-M4"
})
class PrReviewControllerWebTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private PrReviewService prReviewService;

    @Test
    void shouldAcceptAsyncReviewStreamEventsAndDownloadMarkdownReport() throws Exception {
        mockMvc.perform(post("/api/pr-reviews")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prUrl\":\"\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400));

        when(prReviewService.submitAsyncReview(any())).thenReturn(PrReviewDetailVO.builder()
                .reviewId("prrev-abc123")
                .repoKey("owner/demo")
                .prNumber(42)
                .status("QUEUED")
                .eventsUrl("/api/pr-reviews/prrev-abc123/events")
                .reportDownloadUrl("/api/pr-reviews/prrev-abc123/report")
                .build());

        mockMvc.perform(post("/api/pr-reviews")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"prUrl\":\"https://github.com/owner/demo/pull/42\"}"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.reviewId").value("prrev-abc123"))
                .andExpect(jsonPath("$.data.status").value("QUEUED"))
                .andExpect(jsonPath("$.data.eventsUrl").value("/api/pr-reviews/prrev-abc123/events"));

        SseEmitter emitter = new SseEmitter(1000L);
        emitter.complete();
        when(prReviewService.subscribeReviewEvents("prrev-abc123")).thenReturn(emitter);

        mockMvc.perform(get("/api/pr-reviews/prrev-abc123/events")
                        .accept(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON))
                .andExpect(request().asyncStarted());

        when(prReviewService.listReviews(null)).thenReturn(List.of(PrReviewSummaryVO.builder()
                .reviewId("prrev-abc123")
                .repoKey("owner/demo")
                .prNumber(42)
                .riskLevel("HIGH")
                .build()));

        mockMvc.perform(get("/api/pr-reviews"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].reviewId").value("prrev-abc123"));

        when(prReviewService.downloadReport("prrev-abc123"))
                .thenReturn(new PrReviewService.ReportDownloadPayload(
                        "codepulse-pr-review-owner-demo-pr42-prrev-abc123.md",
                        "DATABASE",
                        "# CodePulse PR Report\n- P0: 路径穿越"
                ));

        mockMvc.perform(get("/api/pr-reviews/prrev-abc123/report"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", containsString("text/markdown")))
                .andExpect(header().string("Content-Disposition", containsString("codepulse-pr-review-owner-demo-pr42-prrev-abc123.md")))
                .andExpect(header().string("X-Report-Origin", "DATABASE"))
                .andExpect(content().string(containsString("# CodePulse PR Report")));
    }
}

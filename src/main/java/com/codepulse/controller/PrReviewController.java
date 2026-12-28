package com.codepulse.controller;

import com.codepulse.common.Result;
import com.codepulse.dto.PrReviewDetailVO;
import com.codepulse.dto.PrReviewSummaryVO;
import com.codepulse.dto.SubmitPrReviewRequest;
import com.codepulse.service.review.PrReviewService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 上下文增强型 GitHub PR 异步智能 Code Review 控制器。
 */
@RestController
@RequestMapping("/api/pr-reviews")
@RequiredArgsConstructor
public class PrReviewController {

    private static final MediaType TEXT_MARKDOWN_UTF8 = new MediaType("text", "markdown", StandardCharsets.UTF_8);

    private final PrReviewService prReviewService;

    @PostMapping
    public ResponseEntity<Result<PrReviewDetailVO>> reviewPr(@Valid @RequestBody SubmitPrReviewRequest request) {
        return ResponseEntity.accepted().body(Result.ok(prReviewService.submitAsyncReview(request)));
    }

    @GetMapping(value = "/{reviewId}/events", produces = {MediaType.TEXT_EVENT_STREAM_VALUE, MediaType.APPLICATION_JSON_VALUE})
    public SseEmitter streamReviewEvents(@PathVariable String reviewId) {
        return prReviewService.subscribeReviewEvents(reviewId);
    }

    @GetMapping
    public Result<List<PrReviewSummaryVO>> listReviews(@RequestParam(required = false) String repoKey) {
        return Result.ok(prReviewService.listReviews(repoKey));
    }

    @GetMapping("/{reviewId}")
    public Result<PrReviewDetailVO> getReviewDetail(@PathVariable String reviewId) {
        return Result.ok(prReviewService.getReviewDetail(reviewId));
    }

    @GetMapping("/{reviewId}/report")
    public ResponseEntity<byte[]> downloadMarkdownReport(@PathVariable String reviewId) {
        PrReviewService.ReportDownloadPayload payload = prReviewService.downloadReport(reviewId);
        byte[] bytes = payload.markdown().getBytes(StandardCharsets.UTF_8);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(TEXT_MARKDOWN_UTF8);
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename(payload.fileName(), StandardCharsets.UTF_8)
                .build());
        headers.add("X-Report-Origin", payload.origin());
        return ResponseEntity.ok().headers(headers).body(bytes);
    }
}

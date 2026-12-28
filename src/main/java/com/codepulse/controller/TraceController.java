package com.codepulse.controller;

import com.codepulse.common.Result;
import com.codepulse.dto.PipelineTraceVO;
import com.codepulse.dto.TraceSummaryVO;
import com.codepulse.service.trace.PipelineTraceService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 全链路异步观测 Trace 查询与聚合指标看板控制器。
 */
@RestController
@RequestMapping("/api/traces")
@RequiredArgsConstructor
public class TraceController {

    private final PipelineTraceService pipelineTraceService;

    @GetMapping
    public Result<List<PipelineTraceVO>> listTraces(
            @RequestParam(required = false) String scene,
            @RequestParam(required = false) Long repoId,
            @RequestParam(defaultValue = "30") int limit) {
        return Result.ok(pipelineTraceService.listRecentTraces(scene, repoId, limit));
    }

    @GetMapping("/summary")
    public Result<TraceSummaryVO> getSummary() {
        return Result.ok(pipelineTraceService.getSummary());
    }
}

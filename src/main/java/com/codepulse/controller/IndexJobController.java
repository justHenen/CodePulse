package com.codepulse.controller;

import com.codepulse.common.Result;
import com.codepulse.dto.IndexJobVO;
import com.codepulse.service.index.RepoIndexAppService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 仓库异步索引任务状态查询与 SSE 实时进度流控制器。
 */
@RestController
@RequestMapping("/api/jobs")
@RequiredArgsConstructor
public class IndexJobController {

    private final RepoIndexAppService repoIndexAppService;

    @GetMapping("/{jobId}")
    public Result<IndexJobVO> getJob(@PathVariable String jobId) {
        return Result.ok(repoIndexAppService.getJob(jobId));
    }

    @GetMapping(value = "/{jobId}/events", produces = {MediaType.TEXT_EVENT_STREAM_VALUE, MediaType.APPLICATION_JSON_VALUE})
    public SseEmitter streamJobEvents(@PathVariable String jobId) {
        return repoIndexAppService.subscribeJobEvents(jobId);
    }
}

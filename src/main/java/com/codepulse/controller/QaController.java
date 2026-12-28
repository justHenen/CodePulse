package com.codepulse.controller;

import com.codepulse.dto.ArchitectureQaRequest;
import com.codepulse.service.qa.ArchitectureQaService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 混合检索与精确行号 SSE 流式架构问答控制器。
 */
@RestController
@RequestMapping("/api/qa")
@RequiredArgsConstructor
public class QaController {

    private final ArchitectureQaService architectureQaService;

    @PostMapping(value = "/ask/stream", produces = {MediaType.TEXT_EVENT_STREAM_VALUE, MediaType.APPLICATION_JSON_VALUE})
    public SseEmitter askStream(@Valid @RequestBody ArchitectureQaRequest request) {
        return architectureQaService.askStream(request);
    }
}

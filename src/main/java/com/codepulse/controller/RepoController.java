package com.codepulse.controller;

import com.codepulse.common.Result;
import com.codepulse.dto.RepoDetailVO;
import com.codepulse.dto.RepoProjectVO;
import com.codepulse.dto.SourceSnippetVO;
import com.codepulse.dto.SubmitRepoIndexRequest;
import com.codepulse.dto.SubmitRepoIndexResponse;
import com.codepulse.dto.SymbolPageVO;
import com.codepulse.service.index.RepoIndexAppService;
import com.codepulse.service.qa.SourceSnippetService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * GitHub 代码仓库接入、异步 AST 索引提交与隔离符号查询控制器。
 */
@RestController
@RequestMapping("/api/repos")
@RequiredArgsConstructor
public class RepoController {

    private final RepoIndexAppService repoIndexAppService;
    private final SourceSnippetService sourceSnippetService;

    @PostMapping("/index")
    public Result<SubmitRepoIndexResponse> submitIndex(@Valid @RequestBody SubmitRepoIndexRequest request) {
        return Result.ok(repoIndexAppService.submitIndexJob(request));
    }

    @GetMapping
    public Result<List<RepoProjectVO>> listRepos() {
        return Result.ok(repoIndexAppService.listRepos());
    }

    @GetMapping("/{repoId}")
    public Result<RepoDetailVO> getRepoDetail(@PathVariable Long repoId) {
        return Result.ok(repoIndexAppService.getRepoDetail(repoId));
    }

    @GetMapping("/{repoId}/symbols")
    public Result<SymbolPageVO> listRepoSymbols(
            @PathVariable Long repoId,
            @RequestParam(required = false) String commitSha,
            @RequestParam(required = false) String language,
            @RequestParam(required = false) String symbolType,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return Result.ok(repoIndexAppService.queryRepoSymbols(repoId, commitSha, language, symbolType, keyword, page, size));
    }

    @GetMapping("/{repoId}/source")
    public Result<SourceSnippetVO> getSourceSnippet(
            @PathVariable Long repoId,
            @RequestParam String filePath,
            @RequestParam(required = false) String commitSha,
            @RequestParam(required = false, defaultValue = "1") Integer startLine,
            @RequestParam(required = false) Integer endLine,
            @RequestParam(required = false, defaultValue = "20") Integer contextLines) {
        return Result.ok(sourceSnippetService.getSourceSnippet(repoId, filePath, commitSha, startLine, endLine, contextLines));
    }
}

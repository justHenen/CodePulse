package com.codepulse.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * 提交 GitHub 仓库异步 AST 索引任务的请求参数。
 */
@Data
public class SubmitRepoIndexRequest {

    @NotBlank(message = "GitHub 仓库地址不能为空")
    private String repoUrl;

    private String branch;

    private boolean force;
}

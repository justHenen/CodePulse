package com.codepulse.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 提交 GitHub Pull Request 智能 Code Review 请求体。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SubmitPrReviewRequest {

    @NotBlank(message = "GitHub PR URL 不能为空")
    @Size(max = 512, message = "GitHub PR URL 长度不能超过 512 字符")
    private String prUrl;

    private Long repoId;

    /**
     * 是否忽略相同 PR Head Commit 的历史已完成报告并强制重新审查（默认 {@code false} 优先幂等复用）。
     */
    private boolean force;
}

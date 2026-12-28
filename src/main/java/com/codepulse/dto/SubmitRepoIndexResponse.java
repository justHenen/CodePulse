package com.codepulse.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 提交 GitHub 仓库异步索引任务后的受理响应视图。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SubmitRepoIndexResponse {

    /**
     * 仓库主键 ID。
     */
    private Long repoId;

    /**
     * 规范仓库名（{@code owner/repo}）。
     */
    private String repoKey;

    /**
     * 规范 GitHub HTTPS 地址。
     */
    private String repoUrl;

    /**
     * 解析确认的目标分支名。
     */
    private String branch;

    /**
     * 探测得到的目标 Commit SHA。
     */
    private String commitSha;

    /**
     * 异步索引任务 ID（用于订阅 {@code /api/jobs/{jobId}/events} SSE 进度流）。
     */
    private String jobId;

    /**
     * 当前任务阶段。
     */
    private String stage;

    /**
     * 当前进度百分比（0 ~ 100）。
     */
    private int progress;

    /**
     * 是否命中同 Commit 幂等复用（为 {@code true} 时无需重新执行克隆与向量化）。
     */
    private boolean alreadyIndexed;

    /**
     * 中文受理说明。
     */
    private String message;
}

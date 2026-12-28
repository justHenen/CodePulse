package com.codepulse.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 仓库异步解析与向量索引任务实体（映射 {@code cp_index_job} 表）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("cp_index_job")
public class IndexJob {

    /**
     * 任务自增主键 ID。
     */
    @TableId(type = IdType.AUTO)
    private Long id;

    /**
     * 全局唯一业务任务 ID（如 {@code job-xxxxxxxxxxxx}）。
     */
    private String jobId;

    /**
     * 关联仓库主键 ID（{@code cp_repo_project.id}）。
     */
    private Long repoId;

    /**
     * 目标分支或提交引用。
     */
    private String targetRef;

    /**
     * 本次实际拉取解析的 Commit SHA。
     */
    private String commitSha;

    /**
     * 是否强制重建同一 Commit 的索引。
     */
    private Boolean forceRebuild;

    /**
     * 完成后是否切换仓库生效版本（{@code true}=切换，{@code false}=仅建指定 Commit 索引供 PR 检索）。
     */
    private Boolean activateVersion;

    /**
     * 提交任务的用户 ID（用于零消耗复用时精确退还每日 AI 额度）。
     */
    private Long submitterUserId;

    /**
     * 扣减每日 AI 额度对应的自然日（{@code yyyyMMdd}，防跨零点退错天）。
     */
    private String quotaDate;

    /**
     * 当前阶段（{@code QUEUED / CLONING / PARSING_AST / EMBEDDING / SWITCHING / COMPLETED / FAILED}）。
     */
    private String stage;

    /**
     * 进度百分比（0 ~ 100）。
     */
    private Integer progress;

    /**
     * 当前阶段中文说明或错误摘要。
     */
    private String message;

    /**
     * 入队或重入队可执行时间（兼作同 Commit 冲突退避时间戳）。
     */
    private LocalDateTime queuedAt;

    /**
     * 当前持有执行租约的 Worker 实例标识。
     */
    private String workerId;

    /**
     * 单调递增围栏令牌（抢占与回收时自增，所有状态写入强制 CAS 校验）。
     */
    private Long fenceToken;

    /**
     * 当前执行租约过期时间。
     */
    private LocalDateTime leaseUntil;

    /**
     * 已抢占执行次数（防毒丸任务无限重入）。
     */
    private Integer attemptCount;

    /**
     * 开始执行时间。
     */
    private LocalDateTime startedAt;

    /**
     * 结束时间。
     */
    private LocalDateTime finishedAt;

    /**
     * 创建时间。
     */
    private LocalDateTime createdAt;

    /**
     * 最后更新时间。
     */
    private LocalDateTime updatedAt;
}

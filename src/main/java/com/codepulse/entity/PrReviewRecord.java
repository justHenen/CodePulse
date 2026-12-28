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
 * GitHub PR 智能 Code Review 审查记录实体（对应 {@code cp_pr_review_record} 表）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("cp_pr_review_record")
public class PrReviewRecord {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String reviewId;
    private Long repoId;
    private String repoKey;
    private Integer prNumber;
    private String prUrl;
    private String prTitle;
    private String prAuthor;
    private String baseBranch;
    private String headBranch;
    private String baseCommitSha;
    private String headCommitSha;
    private String indexedCommitSha;
    private Boolean forceReview;
    private Long submitterUserId;
    private String quotaDate;
    private String contextMode;
    private Boolean cacheHit;
    private String reusedFromReviewId;
    private String riskLevel;
    private Integer changedFileCount;
    private Integer addedLines;
    private Integer deletedLines;
    private Integer contextItemCount;
    private Integer p0Count;
    private Integer p1Count;
    private Integer p2Count;
    private String status;
    private LocalDateTime queuedAt;
    private String workerId;
    private Long fenceToken;
    private LocalDateTime leaseUntil;
    private Integer attemptCount;
    private String summary;
    private String findingsJson;
    private String contextsJson;
    private String reportObject;
    private String reportMarkdown;
    private Long reviewCostMs;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}

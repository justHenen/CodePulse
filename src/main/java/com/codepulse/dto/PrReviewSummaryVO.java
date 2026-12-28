package com.codepulse.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * PR 智能 Code Review 历史记录摘要视图。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PrReviewSummaryVO {

    private String reviewId;
    private Long repoId;
    private String repoKey;
    private Integer prNumber;
    private String prUrl;
    private String prTitle;
    private String prAuthor;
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
    private String summary;
    private String reportObject;
    private String reportDownloadUrl;
    private Long reviewCostMs;
    private LocalDateTime createdAt;
}

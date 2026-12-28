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
 * 全链路异步观测 Trace 实体（对应 {@code cp_pipeline_trace} 表）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("cp_pipeline_trace")
public class PipelineTrace {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String traceId;
    private String scene;
    private Long repoId;
    private String repoKey;
    private String commitSha;
    private String question;
    private String rewrittenQuery;
    private String intentType;
    private String fastModelUsed;
    private String chatModelUsed;
    private Boolean cacheHit;
    private Double cacheSimilarity;
    private Boolean refused;
    private Boolean llmCalled;
    private Integer vectorHits;
    private Integer keywordHits;
    private Integer fusedCandidates;
    private Integer rerankedCount;
    private Double maxRerankScore;
    private String topScoresJson;
    private Long rewriteCostMs;
    private Long retrievalCostMs;
    private Long ttftMs;
    private Long llmCostMs;
    private Long totalCostMs;
    private String status;
    private String errorMessage;
    private LocalDateTime createdAt;
}

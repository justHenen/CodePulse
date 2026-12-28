package com.codepulse.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 全链路异步观测 Trace 单条详情视图。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PipelineTraceVO {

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
    private boolean cacheHit;
    private Double cacheSimilarity;
    private boolean refused;
    private boolean llmCalled;
    private int vectorHits;
    private int keywordHits;
    private int fusedCandidates;
    private int rerankedCount;
    private Double maxRerankScore;
    private List<Map<String, Object>> topScores;
    private long rewriteCostMs;
    private long retrievalCostMs;
    private long ttftMs;
    private long llmCostMs;
    private long totalCostMs;
    private String status;
    private String errorMessage;
    private LocalDateTime createdAt;
}

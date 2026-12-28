package com.codepulse.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

/**
 * 全链路观测 Trace 聚合指标看板视图。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TraceSummaryVO {

    private long totalRequests;
    private long qaRequests;
    private long prReviewRequests;
    private long cacheHitCount;
    private double cacheHitRate;
    private long refusedCount;
    private double refusalRate;
    private long avgRetrievalCostMs;
    private long avgCacheHitRetrievalCostMs;
    private long avgCacheMissRetrievalCostMs;
    private long avgTtftMs;
    private long avgTotalCostMs;
    private Map<String, Long> sceneCounts;
}

package com.codepulse.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 混合检索与架构问答执行统计指标视图。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RetrievalStatsVO {

    /**
     * Qdrant 语义向量路召回命中数。
     */
    private int vectorHits;

    /**
     * 精确符号与 BM25 关键词路召回命中数。
     */
    private int keywordHits;

    /**
     * RRF 融合去重后送入 Rerank 的候选数。
     */
    private int fusedCandidates;

    /**
     * Rerank 精排后最终保留的证据数。
     */
    private int rerankedCount;

    /**
     * 本次精排最高相关度得分。
     */
    private double maxRerankScore;

    /**
     * 低分短路拒答置信阈值（默认 0.30）。
     */
    private double minRerankThreshold;

    /**
     * 检索全阶段耗时（毫秒）。
     */
    private long retrievalCostMs;

    /**
     * 是否命中 Redis 混合检索缓存。
     */
    private boolean cacheHit;

    /**
     * 流式首字响应延迟 TTFT（毫秒，拒答时为 0）。
     */
    private long ttftMs;

    /**
     * 大模型生成耗时（毫秒，短路拒答时为 0）。
     */
    private long llmCostMs;

    /**
     * 本次请求总耗时（毫秒）。
     */
    private long totalCostMs;
}

package com.codepulse.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 精确行号溯源架构问答响应视图。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ArchitectureQaResponse {

    private Long repoId;
    private String repoKey;
    private String commitSha;
    private String question;

    /**
     * 全链路观测追踪 ID（对应 {@code cp_pipeline_trace.trace_id}）。
     */
    private String traceId;

    /**
     * 实际调用的主模型名（未调用为空）。
     */
    private String chatModelUsed;

    /**
     * 经精确行号白名单校验与净化后的最终架构回答（低分拒答时为友好拒答说明）。
     */
    private String answer;

    /**
     * 是否触发低分阈值短路拒答（{@code maxRerankScore < minRerankThreshold}）。
     */
    private boolean refused;

    /**
     * 拒答原因说明（正常作答时为空字符串）。
     */
    private String refusalReason;

    /**
     * 本次请求是否实际调用了大模型（短路拒答时严格为 {@code false}）。
     */
    private boolean llmCalled;

    /**
     * 是否因模型漏写引用而自动追加了白名单兜底参考依据。
     */
    private boolean citationFallbackApplied;

    /**
     * 通过白名单校验的可点击精确行号引用清单。
     */
    private List<CitationVO> citations;

    /**
     * 被白名单拦截并移除的非法/幻觉引用原文列表（便于审计观测）。
     */
    private List<String> strippedCitations;

    /**
     * 混合检索与 Rerank 精排证据及各路得分明细。
     */
    private List<RetrievalEvidenceVO> evidences;

    /**
     * 检索与推理耗时统计。
     */
    private RetrievalStatsVO stats;
}

package com.codepulse.service.trace;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.codepulse.dto.PipelineTraceVO;
import com.codepulse.dto.RetrievalEvidenceVO;
import com.codepulse.dto.TraceSummaryVO;
import com.codepulse.entity.PipelineTrace;
import com.codepulse.mapper.PipelineTraceMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 全链路异步观测 Trace 采集与看板统计服务。
 * <p>
 * 使用独立有界线程池 {@code codepulseAsyncExecutor} 异步将各阶段耗时（Query 改写、双路检索、TTFT、LLM 生成、总耗时）、
 * 各路召回分、缓存命中与短路拒答标记持久化至 {@code cp_pipeline_trace}，零阻塞前台问答与 PR 审查响应。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PipelineTraceService {

    private static final TypeReference<List<Map<String, Object>>> SCORE_LIST_TYPE = new TypeReference<>() {
    };

    private final PipelineTraceMapper pipelineTraceMapper;
    private final ObjectMapper objectMapper;

    /**
     * 生成全局唯一全链路 Trace ID。
     *
     * @return {@code tr-xxxxxxxxxxxxxxxx} 格式唯一标识
     */
    public String nextTraceId() {
        return "tr-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    /**
     * 在有界异步线程池中落库全链路 Trace 记录（捕获一切异常绝不反噬主请求）。
     *
     * @param trace 待持久化 Trace 实体
     */
    @Async("traceAsyncExecutor")
    public void recordAsync(PipelineTrace trace) {
        if (trace == null) {
            return;
        }
        try {
            if (trace.getTraceId() == null || trace.getTraceId().isBlank()) {
                trace.setTraceId(nextTraceId());
            }
            if (trace.getCreatedAt() == null) {
                trace.setCreatedAt(LocalDateTime.now());
            }
            pipelineTraceMapper.insert(trace);
        } catch (Exception ex) {
            log.warn("异步写入全链路 Trace 失败（已忽略，不影响主业务）: traceId={}, reason={}",
                    trace.getTraceId(), ex.getMessage());
        }
    }

    /**
     * 将混合检索 Top 证据压缩序列化为各路召回分明细 JSON。
     *
     * @param evidences 检索证据列表
     * @return JSON 数组文本
     */
    public String serializeTopScores(List<RetrievalEvidenceVO> evidences) {
        if (evidences == null || evidences.isEmpty()) {
            return "[]";
        }
        List<Map<String, Object>> compact = new ArrayList<>();
        int limit = Math.min(6, evidences.size());
        for (int i = 0; i < limit; i++) {
            RetrievalEvidenceVO ev = evidences.get(i);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("citation", ev.getCitationTag());
            item.put("symbol", ev.getSymbolName());
            item.put("sources", ev.getRecallSources());
            item.put("vectorScore", ev.getVectorScore());
            item.put("keywordScore", ev.getKeywordScore());
            item.put("rrfScore", ev.getRrfScore());
            item.put("rerankScore", ev.getRerankScore());
            compact.add(item);
        }
        try {
            return objectMapper.writeValueAsString(compact);
        } catch (Exception ex) {
            return "[]";
        }
    }

    /**
     * 按场景或仓库过滤查询最近的全链路观测 Trace 列表。
     *
     * @param scene  可选业务场景（{@code QA_ASK / QA_STREAM / QA_SEARCH / PR_REVIEW}）
     * @param repoId 可选仓库主键 ID
     * @param limit  返回条数上限（1 ~ 100，默认 30）
     * @return 倒序排列的 Trace 列表
     */
    public List<PipelineTraceVO> listRecentTraces(String scene, Long repoId, int limit) {
        int safeLimit = Math.max(1, Math.min(100, limit));
        LambdaQueryWrapper<PipelineTrace> wrapper = new LambdaQueryWrapper<PipelineTrace>()
                .orderByDesc(PipelineTrace::getId)
                .last("LIMIT " + safeLimit);
        if (scene != null && !scene.isBlank()) {
            wrapper.eq(PipelineTrace::getScene, scene.trim().toUpperCase());
        }
        if (repoId != null) {
            wrapper.eq(PipelineTrace::getRepoId, repoId);
        }
        return pipelineTraceMapper.selectList(wrapper).stream()
                .map(this::toVO)
                .toList();
    }

    /**
     * 基于最近 200 条观测记录聚合计算核心可观测与成本指标（缓存命中率、拒答率、平均 TTFT 与检索耗时）。
     *
     * @return 观测汇总看板视图
     */
    public TraceSummaryVO getSummary() {
        List<PipelineTrace> rows = pipelineTraceMapper.selectList(new LambdaQueryWrapper<PipelineTrace>()
                .orderByDesc(PipelineTrace::getId)
                .last("LIMIT 200"));
        if (rows == null || rows.isEmpty()) {
            return TraceSummaryVO.builder()
                    .totalRequests(0)
                    .qaRequests(0)
                    .prReviewRequests(0)
                    .cacheHitCount(0)
                    .cacheHitRate(0.0d)
                    .refusedCount(0)
                    .refusalRate(0.0d)
                    .avgRetrievalCostMs(0)
                    .avgCacheHitRetrievalCostMs(0)
                    .avgCacheMissRetrievalCostMs(0)
                    .avgTtftMs(0)
                    .avgTotalCostMs(0)
                    .sceneCounts(Map.of())
                    .build();
        }

        long qaCount = 0;
        long prCount = 0;
        long cacheHits = 0;
        long refusedCount = 0;
        long retrievalSum = 0;
        long retrievalSamples = 0;
        long cacheHitRetrievalSum = 0;
        long cacheHitRetrievalSamples = 0;
        long cacheMissRetrievalSum = 0;
        long cacheMissRetrievalSamples = 0;
        long ttftSum = 0;
        long ttftSamples = 0;
        long totalCostSum = 0;
        Map<String, Long> sceneCounts = new LinkedHashMap<>();

        for (PipelineTrace row : rows) {
            String sc = row.getScene() == null ? "UNKNOWN" : row.getScene();
            sceneCounts.merge(sc, 1L, Long::sum);
            boolean isQaScene = sc.startsWith("QA_");
            if (isQaScene) {
                qaCount++;
            } else if ("PR_REVIEW".equals(sc)) {
                prCount++;
            }
            boolean isCacheHit = Boolean.TRUE.equals(row.getCacheHit());
            if (isCacheHit) {
                cacheHits++;
            }
            if (Boolean.TRUE.equals(row.getRefused())) {
                refusedCount++;
            }
            if (row.getRetrievalCostMs() != null) {
                long rCost = row.getRetrievalCostMs();
                if (rCost > 0 || (isQaScene && isCacheHit && rCost >= 0)) {
                    retrievalSum += rCost;
                    retrievalSamples++;
                }
                if (isQaScene && rCost >= 0) {
                    if (isCacheHit) {
                        cacheHitRetrievalSum += rCost;
                        cacheHitRetrievalSamples++;
                    } else if (rCost > 0) {
                        cacheMissRetrievalSum += rCost;
                        cacheMissRetrievalSamples++;
                    }
                }
            }
            if (row.getTtftMs() != null && row.getTtftMs() > 0) {
                ttftSum += row.getTtftMs();
                ttftSamples++;
            }
            if (row.getTotalCostMs() != null) {
                totalCostSum += row.getTotalCostMs();
            }
        }

        long total = rows.size();
        double cacheHitRate = qaCount > 0 ? roundRate((double) cacheHits / qaCount) : 0.0d;
        double refusalRate = qaCount > 0 ? roundRate((double) refusedCount / qaCount) : 0.0d;

        return TraceSummaryVO.builder()
                .totalRequests(total)
                .qaRequests(qaCount)
                .prReviewRequests(prCount)
                .cacheHitCount(cacheHits)
                .cacheHitRate(cacheHitRate)
                .refusedCount(refusedCount)
                .refusalRate(refusalRate)
                .avgRetrievalCostMs(retrievalSamples > 0 ? retrievalSum / retrievalSamples : 0L)
                .avgCacheHitRetrievalCostMs(cacheHitRetrievalSamples > 0 ? cacheHitRetrievalSum / cacheHitRetrievalSamples : 0L)
                .avgCacheMissRetrievalCostMs(cacheMissRetrievalSamples > 0 ? cacheMissRetrievalSum / cacheMissRetrievalSamples : 0L)
                .avgTtftMs(ttftSamples > 0 ? ttftSum / ttftSamples : 0L)
                .avgTotalCostMs(totalCostSum / total)
                .sceneCounts(sceneCounts)
                .build();
    }

    private PipelineTraceVO toVO(PipelineTrace t) {
        return PipelineTraceVO.builder()
                .traceId(t.getTraceId())
                .scene(t.getScene())
                .repoId(t.getRepoId())
                .repoKey(t.getRepoKey())
                .commitSha(t.getCommitSha())
                .question(t.getQuestion())
                .rewrittenQuery(t.getRewrittenQuery())
                .intentType(t.getIntentType())
                .fastModelUsed(t.getFastModelUsed())
                .chatModelUsed(t.getChatModelUsed())
                .cacheHit(Boolean.TRUE.equals(t.getCacheHit()))
                .cacheSimilarity(t.getCacheSimilarity())
                .refused(Boolean.TRUE.equals(t.getRefused()))
                .llmCalled(Boolean.TRUE.equals(t.getLlmCalled()))
                .vectorHits(t.getVectorHits() != null ? t.getVectorHits() : 0)
                .keywordHits(t.getKeywordHits() != null ? t.getKeywordHits() : 0)
                .fusedCandidates(t.getFusedCandidates() != null ? t.getFusedCandidates() : 0)
                .rerankedCount(t.getRerankedCount() != null ? t.getRerankedCount() : 0)
                .maxRerankScore(t.getMaxRerankScore())
                .topScores(parseScores(t.getTopScoresJson()))
                .rewriteCostMs(t.getRewriteCostMs() != null ? t.getRewriteCostMs() : 0L)
                .retrievalCostMs(t.getRetrievalCostMs() != null ? t.getRetrievalCostMs() : 0L)
                .ttftMs(t.getTtftMs() != null ? t.getTtftMs() : 0L)
                .llmCostMs(t.getLlmCostMs() != null ? t.getLlmCostMs() : 0L)
                .totalCostMs(t.getTotalCostMs() != null ? t.getTotalCostMs() : 0L)
                .status(t.getStatus())
                .errorMessage(t.getErrorMessage())
                .createdAt(t.getCreatedAt())
                .build();
    }

    private List<Map<String, Object>> parseScores(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, SCORE_LIST_TYPE);
        } catch (Exception ex) {
            return List.of();
        }
    }

    private double roundRate(double raw) {
        return Math.round(raw * 10000.0d) / 10000.0d;
    }
}

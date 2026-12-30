package com.codepulse.service.eval.retrieval;

import com.codepulse.service.retrieval.RetrievedCodeCandidate;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * RAG 检索消融指标计算引擎（1B）。
 * <p>
 * 明确且可复现的命中与计分口径：
 * <ul>
 *     <li><strong>跨版本/跨仓库隔离</strong>：候选切片必须同时匹配目标 {@code repoId} 与 {@code commitSha}，否则一律判未命中；</li>
 *     <li><strong>核心行为区间覆盖命中口径</strong>：同一 {@code filePath} 下，若标准证据区间长度为 {@code L}，
 *         单行证据（{@code L=1}）须覆盖该行；多行证据（{@code L>=2}）须至少覆盖
 *         {@code max(2, ceil(L * 0.50))} 行（即不低于 50% 核心行为行且杜绝单行声明/边缘擦边得分，
 *         同时不要求行窗完整覆盖超长方法全段）；</li>
 *     <li><strong>按证据去重的宏 Recall@5</strong>：每道题对 Top-5 候选按唯一 {@code evidenceId} 去重统计必需证据命中占比，
 *         即使多条重叠切片命中同一条证据也仅计一次，再对全部评测题目（含失败样本）求算术平均；</li>
 *     <li><strong>失败样本计入分母</strong>：发生致命失败的查询 {@code Hit@5=0 / Recall@5=0 / MRR@5=0}，绝不跳过样本虚高指标。</li>
 * </ul>
 */
public final class RetrievalEvalMetrics {

    /**
     * 核心行为证据区间最小覆盖比例（50%）。
     */
    public static final double MIN_EVIDENCE_COVERAGE_RATIO = 0.50d;

    /**
     * 评估截断位次（Top-5）。
     */
    public static final int EVAL_TOP_K = 5;

    private RetrievalEvalMetrics() {
    }

    /**
     * 判断单条候选切片是否命中指定标准证据（严格校验 {@code repoId + commitSha + filePath} 及核心行覆盖阈值）。
     *
     * @param expectedRepoId    目标仓库逻辑主键 ID
     * @param expectedCommitSha 目标固定 Commit SHA
     * @param evidence          标准证据定义
     * @param candidate         待判定候选代码切片
     * @return 是否有效命中
     */
    public static boolean isEvidenceMatched(Long expectedRepoId,
                                            String expectedCommitSha,
                                            RetrievalEvalDataset.EvidenceSpec evidence,
                                            RetrievedCodeCandidate candidate) {
        if (expectedRepoId == null || expectedCommitSha == null || evidence == null || candidate == null) {
            return false;
        }
        // 1. 严格跨仓库与跨 Commit 版本隔离
        if (!Objects.equals(expectedRepoId, candidate.getRepoId())
                || !Objects.equals(expectedCommitSha, candidate.getCommitSha())) {
            return false;
        }
        // 2. 精确 POSIX 文件路径匹配
        if (!Objects.equals(evidence.filePath(), candidate.getFilePath())) {
            return false;
        }
        // 3. 合法行号范围检查
        int cStart = candidate.getStartLine();
        int cEnd = candidate.getEndLine();
        int eStart = evidence.startLine();
        int eEnd = evidence.endLine();
        if (cStart < 1 || cEnd < cStart || eStart < 1 || eEnd < eStart) {
            return false;
        }
        // 4. 计算重叠行数并执行核心行为区间覆盖阈值判定
        int overlapLines = Math.max(0, Math.min(cEnd, eEnd) - Math.max(cStart, eStart) + 1);
        int evidenceLines = eEnd - eStart + 1;
        int requiredOverlap = requiredOverlapLines(evidenceLines);
        return overlapLines >= requiredOverlap;
    }

    /**
     * 计算给定证据区间长度对应的最少重叠行数阈值。
     * <p>
     * 单行证据需要 1 行；长度 >= 2 的核心区间需要 {@code max(2, ceil(length * 0.50))} 行，
     * 避免切片仅擦到方法声明或 1 行边界即误算命中。
     *
     * @param evidenceLineCount 证据区间行数
     * @return 判定命中所需的最少重叠行数
     */
    public static int requiredOverlapLines(int evidenceLineCount) {
        if (evidenceLineCount <= 1) {
            return 1;
        }
        int halfCeil = (int) Math.ceil(evidenceLineCount * MIN_EVIDENCE_COVERAGE_RATIO);
        return Math.min(evidenceLineCount, Math.max(2, halfCeil));
    }

    /**
     * 对单题单组执行结果计算 {@code Hit@5}、按证据去重的 {@code Recall@5} 与 {@code MRR@5}。
     *
     * @param question 评测题目（含必需证据清单）
     * @param run      单题单组执行轨迹
     * @return 单题指标结果
     */
    public static QueryMetrics evaluateQuery(RetrievalEvalDataset.EvalQuestion question,
                                             RetrievalAblationRunner.QueryGroupRun run) {
        List<RetrievalEvalDataset.EvidenceSpec> requiredEvidences = question.requiredEvidences();
        int requiredCount = requiredEvidences.size();

        if (run.failed() || run.finalCandidates() == null || run.finalCandidates().isEmpty() || requiredCount == 0) {
            return new QueryMetrics(
                    question.id(),
                    question.repoKey(),
                    question.category(),
                    run.group(),
                    false,
                    0.0d,
                    0.0d,
                    0,
                    requiredCount,
                    0,
                    List.of(),
                    run.timingsMs().totalMs(),
                    run.failed(),
                    run.degraded(),
                    run.crossScopeFilteredCount()
            );
        }

        int topLimit = Math.min(EVAL_TOP_K, run.finalCandidates().size());
        Set<String> matchedEvidenceIds = new LinkedHashSet<>();
        int firstHitRank = 0;

        for (int rankIdx = 0; rankIdx < topLimit; rankIdx++) {
            RetrievedCodeCandidate candidate = run.finalCandidates().get(rankIdx);
            boolean candidateMatchedAny = false;
            for (RetrievalEvalDataset.EvidenceSpec ev : requiredEvidences) {
                if (isEvidenceMatched(run.repoId(), run.commitSha(), ev, candidate)) {
                    // 按 evidenceId 去重：同一证据被多个重叠切片命中也仅计入 1 次
                    matchedEvidenceIds.add(ev.evidenceId());
                    candidateMatchedAny = true;
                }
            }
            if (candidateMatchedAny && firstHitRank == 0) {
                firstHitRank = rankIdx + 1;
            }
        }

        boolean hitAt5 = !matchedEvidenceIds.isEmpty();
        double recallAt5 = (double) matchedEvidenceIds.size() / (double) requiredCount;
        double mrrAt5 = firstHitRank > 0 ? (1.0d / firstHitRank) : 0.0d;

        return new QueryMetrics(
                question.id(),
                question.repoKey(),
                question.category(),
                run.group(),
                hitAt5,
                recallAt5,
                mrrAt5,
                matchedEvidenceIds.size(),
                requiredCount,
                firstHitRank,
                List.copyOf(matchedEvidenceIds),
                run.timingsMs().totalMs(),
                run.failed(),
                run.degraded(),
                run.crossScopeFilteredCount()
        );
    }

    /**
     * 对整次五组消融运行结果汇总总体、按题型与按仓库的完整评估指标。
     *
     * @param execution 消融运行结果
     * @return 按实验组排列的汇总指标映射
     */
    public static Map<RetrievalAblationGroup, GroupMetricsReport> evaluateAll(
            RetrievalAblationRunner.AblationExecutionResult execution) {
        Map<String, RetrievalEvalDataset.EvalQuestion> questionMap = new LinkedHashMap<>();
        for (RetrievalEvalDataset.EvalQuestion q : execution.selectedQuestions()) {
            questionMap.put(q.id(), q);
        }

        Map<RetrievalAblationGroup, GroupMetricsReport> reports = new LinkedHashMap<>();
        for (Map.Entry<RetrievalAblationGroup, List<RetrievalAblationRunner.QueryGroupRun>> entry
                : execution.runsByGroup().entrySet()) {
            RetrievalAblationGroup group = entry.getKey();
            List<QueryMetrics> queryMetrics = new ArrayList<>(entry.getValue().size());
            for (RetrievalAblationRunner.QueryGroupRun run : entry.getValue()) {
                RetrievalEvalDataset.EvalQuestion question = questionMap.get(run.questionId());
                if (question == null) {
                    throw new IllegalStateException("未找到题目定义: " + run.questionId());
                }
                queryMetrics.add(evaluateQuery(question, run));
            }

            SliceMetrics overall = aggregateSlice(queryMetrics);

            Map<RetrievalEvalDataset.QuestionCategory, List<QueryMetrics>> groupedByCat =
                    new EnumMap<>(RetrievalEvalDataset.QuestionCategory.class);
            Map<String, List<QueryMetrics>> groupedByRepo = new LinkedHashMap<>();
            for (QueryMetrics qm : queryMetrics) {
                groupedByCat.computeIfAbsent(qm.category(), k -> new ArrayList<>()).add(qm);
                groupedByRepo.computeIfAbsent(qm.repoKey(), k -> new ArrayList<>()).add(qm);
            }

            Map<RetrievalEvalDataset.QuestionCategory, SliceMetrics> byCategory =
                    new EnumMap<>(RetrievalEvalDataset.QuestionCategory.class);
            for (RetrievalEvalDataset.QuestionCategory cat : RetrievalEvalDataset.QuestionCategory.values()) {
                List<QueryMetrics> slice = groupedByCat.get(cat);
                if (slice != null && !slice.isEmpty()) {
                    byCategory.put(cat, aggregateSlice(slice));
                }
            }

            Map<String, SliceMetrics> byRepo = new LinkedHashMap<>();
            for (Map.Entry<String, List<QueryMetrics>> repoEntry : groupedByRepo.entrySet()) {
                byRepo.put(repoEntry.getKey(), aggregateSlice(repoEntry.getValue()));
            }

            reports.put(group, new GroupMetricsReport(group, overall, byCategory, byRepo, List.copyOf(queryMetrics)));
        }
        return reports;
    }

    /**
     * 对一组单题指标聚合计算总体或切片的 Hit@5、宏 Recall@5、MRR@5 与 P50/P95 耗时。
     *
     * @param list 单题指标列表
     * @return 聚合指标
     */
    public static SliceMetrics aggregateSlice(List<QueryMetrics> list) {
        if (list == null || list.isEmpty()) {
            return new SliceMetrics(0, 0, 0, 0.0d, 0.0d, 0.0d, 0L, 0L, 0.0d, 0);
        }
        int total = list.size();
        int hits = 0;
        int failed = 0;
        int degraded = 0;
        int crossScopeFiltered = 0;
        double sumRecall = 0.0d;
        double sumMrr = 0.0d;
        long sumLatency = 0L;
        long[] latencies = new long[total];

        for (int i = 0; i < total; i++) {
            QueryMetrics m = list.get(i);
            if (m.hitAt5()) {
                hits++;
            }
            if (m.failed()) {
                failed++;
            }
            if (m.degraded()) {
                degraded++;
            }
            crossScopeFiltered += m.crossScopeFilteredCount();
            sumRecall += m.recallAt5();
            sumMrr += m.mrrAt5();
            sumLatency += m.latencyMs();
            latencies[i] = m.latencyMs();
        }
        Arrays.sort(latencies);
        return new SliceMetrics(
                total,
                failed,
                degraded,
                round4((double) hits / total),
                round4(sumRecall / total),
                round4(sumMrr / total),
                percentileNearestRank(latencies, 0.50d),
                percentileNearestRank(latencies, 0.95d),
                round2((double) sumLatency / total),
                crossScopeFiltered
        );
    }

    /**
     * 使用最近秩法（nearest-rank）计算排序数组的百分位数。
     *
     * @param sorted 已升序排列的延迟样本数组
     * @param p      分位点（如 0.50 或 0.95）
     * @return 对应百分位值
     */
    public static long percentileNearestRank(long[] sorted, double p) {
        if (sorted == null || sorted.length == 0) {
            return 0L;
        }
        int idx = (int) Math.ceil(p * sorted.length) - 1;
        int clamped = Math.max(0, Math.min(sorted.length - 1, idx));
        return sorted[clamped];
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0d) / 10000.0d;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0d) / 100.0d;
    }

    /**
     * 单道题在单个实验组下的指标结果。
     */
    public record QueryMetrics(
            String questionId,
            String repoKey,
            RetrievalEvalDataset.QuestionCategory category,
            RetrievalAblationGroup group,
            boolean hitAt5,
            double recallAt5,
            double mrrAt5,
            int matchedRequiredCount,
            int totalRequiredCount,
            int firstHitRank,
            List<String> matchedEvidenceIds,
            long latencyMs,
            boolean failed,
            boolean degraded,
            int crossScopeFilteredCount
    ) {
    }

    /**
     * 总体、单分类或单仓库维度的聚合指标。
     */
    public record SliceMetrics(
            int totalQueries,
            int failedQueries,
            int degradedQueries,
            double hitAt5,
            double macroRecallAt5,
            double mrrAt5,
            long p50LatencyMs,
            long p95LatencyMs,
            double avgLatencyMs,
            int totalCrossScopeFiltered
    ) {
    }

    /**
     * 单个实验组（A-E）的完整指标报告（总体 + 按题型 + 按仓库 + 逐题明细）。
     */
    public record GroupMetricsReport(
            RetrievalAblationGroup group,
            SliceMetrics overall,
            Map<RetrievalEvalDataset.QuestionCategory, SliceMetrics> byCategory,
            Map<String, SliceMetrics> byRepo,
            List<QueryMetrics> perQuery
    ) {
    }
}

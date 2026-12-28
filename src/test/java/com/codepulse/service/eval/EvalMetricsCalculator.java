package com.codepulse.service.eval;

import com.codepulse.dto.PrReviewFindingVO;
import com.codepulse.service.review.PrReviewEngine;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * PR 审查真实评测指标计算器。
 * <p>
 * 严格遵循以下评测口径：
 * <ol>
 *     <li>仅按文件路径 + 行号区间交集（允许前后 {@value #LINE_TOLERANCE} 行容差）自动判定「位置命中」，
 *         严禁使用关键词匹配；最终根因正确性需结合报告中的 {@code title} 与 {@code evidence} 人工核对；</li>
 *     <li>正常 PR（{@code CLEAN}）出现任意 {@code P0} 或 {@code P1} 缺陷即计为误报；</li>
 *     <li>评审引擎抛出异常（如输出 JSON 不可解析或网络失败）时按失败计入 {@code failedCases}，
 *         且<strong>不得从召回率或误报率分母中剔除</strong>；</li>
 *     <li>支持多次重复运行（{@code runs = N}）后汇总每次结果与算术均值。</li>
 * </ol>
 */
public final class EvalMetricsCalculator {

    /**
     * 位置命中允许的行号容差（±3 行）。
     */
    public static final int LINE_TOLERANCE = 3;

    private EvalMetricsCalculator() {
    }

    /**
     * 判断单条模型缺陷是否与单个标准位置发生文件一致且带容差的行号交集。
     *
     * @param finding  模型输出的缺陷
     * @param expected 数据集标注的标准缺陷位置
     * @return {@code true} 表示位置命中
     */
    public static boolean matchesLocation(PrReviewFindingVO finding, EvalDatasetLoader.ExpectedLocation expected) {
        if (finding == null || expected == null) {
            return false;
        }
        String findingPath = normalizePath(finding.getFilePath());
        String expectedPath = normalizePath(expected.filePath());
        if (findingPath.isEmpty() || !findingPath.equals(expectedPath)) {
            return false;
        }
        int fStart = Math.max(1, finding.getStartLine());
        int fEnd = Math.max(fStart, finding.getEndLine());
        int eStart = Math.max(1, expected.startLine() - LINE_TOLERANCE);
        int eEnd = Math.max(expected.startLine(), expected.endLine()) + LINE_TOLERANCE;
        return fStart <= eEnd && fEnd >= eStart;
    }

    /**
     * 判断某条缺陷是否属于 {@code P0} 或 {@code P1} 高严重级告警（用于 {@code CLEAN} 样例误报判定）。
     */
    public static boolean isBlockingOrSevere(PrReviewFindingVO finding) {
        if (finding == null || finding.getSeverity() == null) {
            return false;
        }
        String sev = finding.getSeverity().trim().toUpperCase(Locale.ROOT);
        return "P0".equals(sev) || "P1".equals(sev);
    }

    /**
     * 将单次成功执行的引擎结果转化为样例评测结果（自动判定位置命中 / 误报，并保留标题与证据供人工核对）。
     *
     * @param evalCase  评测样例
     * @param result    评审引擎返回结果
     * @param latencyMs 本次评审耗时（毫秒）
     * @return 单样例评测结果
     */
    public static CaseOutcome evaluateSuccess(EvalDatasetLoader.EvalCase evalCase,
                                              PrReviewEngine.ReviewEngineResult result,
                                              long latencyMs) {
        List<PrReviewFindingVO> findings = (result != null && result.findings() != null)
                ? result.findings()
                : List.of();

        boolean locationHit = false;
        boolean falsePositive = false;
        List<FindingSnapshot> snapshots = new ArrayList<>(findings.size());

        for (PrReviewFindingVO finding : findings) {
            boolean matched = false;
            if (evalCase.type() == EvalDatasetLoader.CaseType.DEFECT && evalCase.expectedLocations() != null) {
                for (EvalDatasetLoader.ExpectedLocation loc : evalCase.expectedLocations()) {
                    if (matchesLocation(finding, loc)) {
                        matched = true;
                        locationHit = true;
                        break;
                    }
                }
            }
            if (evalCase.type() == EvalDatasetLoader.CaseType.CLEAN && isBlockingOrSevere(finding)) {
                falsePositive = true;
            }
            snapshots.add(new FindingSnapshot(
                    safe(finding.getSeverity()),
                    safe(finding.getDimension()),
                    safe(finding.getTitle()),
                    normalizePath(finding.getFilePath()),
                    finding.getStartLine(),
                    finding.getEndLine(),
                    safe(finding.getEvidence()),
                    matched
            ));
        }

        int agentSteps = result != null ? result.agentSteps() : 0;
        List<String> toolTrace = (result != null && result.agentToolTrace() != null)
                ? List.copyOf(result.agentToolTrace())
                : List.of();

        return new CaseOutcome(
                evalCase.id(),
                evalCase.repo(),
                evalCase.type(),
                evalCase.crossFile(),
                evalCase.needsReview(),
                false,
                "",
                locationHit,
                falsePositive,
                Math.max(0L, latencyMs),
                agentSteps,
                toolTrace.size(),
                toolTrace,
                evalCase.expectedLocations() == null ? List.of() : List.copyOf(evalCase.expectedLocations()),
                safe(evalCase.rootCause()),
                List.copyOf(snapshots)
        );
    }

    /**
     * 将引擎抛出异常的样例记录为失败（保留在所有指标分母中，不剔除）。
     *
     * @param evalCase  评测样例
     * @param latencyMs 失败前耗时（毫秒）
     * @param toolTrace 失败前已记录的工具调用轨迹（可为空）
     * @param error     引擎抛出的异常
     * @return 失败态单样例评测结果
     */
    public static CaseOutcome evaluateFailure(EvalDatasetLoader.EvalCase evalCase,
                                              long latencyMs,
                                              List<String> toolTrace,
                                              Throwable error) {
        String message = error == null ? "未知异常"
                : error.getClass().getSimpleName() + ": " + safe(error.getMessage());
        List<String> safeTrace = toolTrace == null ? List.of() : List.copyOf(toolTrace);
        return new CaseOutcome(
                evalCase.id(),
                evalCase.repo(),
                evalCase.type(),
                evalCase.crossFile(),
                evalCase.needsReview(),
                true,
                message,
                false,
                false,
                Math.max(0L, latencyMs),
                0,
                safeTrace.size(),
                safeTrace,
                evalCase.expectedLocations() == null ? List.of() : List.copyOf(evalCase.expectedLocations()),
                safe(evalCase.rootCause()),
                List.of()
        );
    }

    /**
     * 汇总单轮评测（某个模式在全部选定样例上的一次完整执行）的各项统计指标。
     * <p>
     * 失败样例保留在 {@code totalCases}、{@code defectCases}、{@code crossFileDefectCases}、{@code cleanCases} 分母中。
     *
     * @param mode     评测模式（{@code DIFF_ONLY} 或 {@code AGENT}）
     * @param runIndex 第几轮（1-based）
     * @param outcomes 本轮全部样例结果
     * @return 单轮汇总统计
     */
    public static RunSummary summarizeRun(EvalMode mode, int runIndex, List<CaseOutcome> outcomes) {
        int totalCases = outcomes.size();
        int defectCases = 0;
        int defectHits = 0;
        int crossFileDefectCases = 0;
        int crossFileHits = 0;
        int cleanCases = 0;
        int cleanFalsePositives = 0;
        int failedCases = 0;
        long totalFindings = 0;
        long totalLatencyMs = 0;
        long totalToolCalls = 0;

        for (CaseOutcome o : outcomes) {
            if (o.failed()) {
                failedCases++;
            }
            if (o.type() == EvalDatasetLoader.CaseType.DEFECT) {
                defectCases++;
                if (o.locationHit()) {
                    defectHits++;
                }
                if (o.crossFile()) {
                    crossFileDefectCases++;
                    if (o.locationHit()) {
                        crossFileHits++;
                    }
                }
            } else {
                cleanCases++;
                if (o.falsePositive()) {
                    cleanFalsePositives++;
                }
            }
            totalFindings += o.findings().size();
            totalLatencyMs += o.latencyMs();
            totalToolCalls += o.toolCallCount();
        }

        double defectRecall = ratio(defectHits, defectCases);
        double crossFileRecall = ratio(crossFileHits, crossFileDefectCases);
        double falsePositiveRate = ratio(cleanFalsePositives, cleanCases);
        double avgFindingsPerPr = ratio(totalFindings, totalCases);
        double avgLatencyMs = ratio(totalLatencyMs, totalCases);
        double avgToolCalls = ratio(totalToolCalls, totalCases);

        return new RunSummary(
                mode,
                runIndex,
                totalCases,
                defectCases,
                defectHits,
                defectRecall,
                crossFileDefectCases,
                crossFileHits,
                crossFileRecall,
                cleanCases,
                cleanFalsePositives,
                falsePositiveRate,
                avgFindingsPerPr,
                avgLatencyMs,
                avgToolCalls,
                failedCases,
                List.copyOf(outcomes)
        );
    }

    /**
     * 将同一模式下多次重复运行（{@code N >= 1}）的结果聚合，计算跨轮次均值并保留每轮明细。
     *
     * @param mode 评测模式
     * @param runs 各轮汇总结果
     * @return 聚合统计报告
     */
    public static AggregatedModeReport aggregateRuns(EvalMode mode, List<RunSummary> runs) {
        if (runs == null || runs.isEmpty()) {
            return new AggregatedModeReport(mode, 0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0, 0.0, List.of());
        }
        int n = runs.size();
        double sumDefectRecall = 0.0;
        double sumCrossFileRecall = 0.0;
        double sumFpRate = 0.0;
        double sumAvgFindings = 0.0;
        double sumAvgLatency = 0.0;
        double sumAvgTools = 0.0;
        int totalFailures = 0;

        for (RunSummary r : runs) {
            sumDefectRecall += r.defectRecall();
            sumCrossFileRecall += r.crossFileRecall();
            sumFpRate += r.falsePositiveRate();
            sumAvgFindings += r.avgFindingsPerPr();
            sumAvgLatency += r.avgLatencyMs();
            sumAvgTools += r.avgToolCalls();
            totalFailures += r.failedCases();
        }

        return new AggregatedModeReport(
                mode,
                n,
                sumDefectRecall / n,
                sumCrossFileRecall / n,
                sumFpRate / n,
                sumAvgFindings / n,
                sumAvgLatency / n,
                sumAvgTools / n,
                totalFailures,
                totalFailures / (double) n,
                List.copyOf(runs)
        );
    }

    private static double ratio(long numerator, long denominator) {
        return denominator <= 0 ? 0.0 : (double) numerator / (double) denominator;
    }

    private static String normalizePath(String rawPath) {
        if (rawPath == null) {
            return "";
        }
        String clean = rawPath.trim().replace('\\', '/');
        while (clean.startsWith("/")) {
            clean = clean.substring(1);
        }
        return clean;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    /**
     * 评测模式枚举：纯 Diff 对照组 vs 多步 Tool Calling Agent 实验组。
     */
    public enum EvalMode {
        DIFF_ONLY,
        AGENT
    }

    /**
     * 模型输出的单条缺陷快照（保留标题与证据供人工确认根因）。
     */
    public record FindingSnapshot(
            String severity,
            String dimension,
            String title,
            String filePath,
            int startLine,
            int endLine,
            String evidence,
            boolean matchedExpectedLocation
    ) {
    }

    /**
     * 单个样例在单轮评测中的完整结果。
     */
    public record CaseOutcome(
            String caseId,
            String repo,
            EvalDatasetLoader.CaseType type,
            boolean crossFile,
            boolean needsReview,
            boolean failed,
            String errorMessage,
            boolean locationHit,
            boolean falsePositive,
            long latencyMs,
            int agentSteps,
            int toolCallCount,
            List<String> toolTrace,
            List<EvalDatasetLoader.ExpectedLocation> expectedLocations,
            String expectedRootCause,
            List<FindingSnapshot> findings
    ) {
    }

    /**
     * 单轮评测汇总统计。
     */
    public record RunSummary(
            EvalMode mode,
            int runIndex,
            int totalCases,
            int defectCases,
            int defectHits,
            double defectRecall,
            int crossFileDefectCases,
            int crossFileHits,
            double crossFileRecall,
            int cleanCases,
            int cleanFalsePositives,
            double falsePositiveRate,
            double avgFindingsPerPr,
            double avgLatencyMs,
            double avgToolCalls,
            int failedCases,
            List<CaseOutcome> outcomes
    ) {
    }

    /**
     * 同一模式跨 N 轮重复运行的聚合报告。
     */
    public record AggregatedModeReport(
            EvalMode mode,
            int runCount,
            double meanDefectRecall,
            double meanCrossFileRecall,
            double meanFalsePositiveRate,
            double meanFindingsPerPr,
            double meanLatencyMs,
            double meanToolCalls,
            int totalFailures,
            double meanFailuresPerRun,
            List<RunSummary> runs
    ) {
    }
}

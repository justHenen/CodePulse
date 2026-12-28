package com.codepulse.service.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * 评测结果输出器：将 {@code DIFF_ONLY} 与 {@code AGENT} 的多次运行明细及均值写入 {@code target/eval/} 下的
 * JSON 与 Markdown 报告，供后续复盘与人工核对根因。
 */
public final class EvalReportWriter {

    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private EvalReportWriter() {
    }

    /**
     * 将完整评测报告同时输出为时间戳归档文件与 {@code latest-report.*} 快捷文件。
     *
     * @param outputDir    输出目录（如 {@code target/eval}）
     * @param report       完整评测报告对象
     * @param objectMapper JSON 序列化器
     * @return 生成的 Markdown 报告路径
     */
    public static Path writeReports(Path outputDir, FullEvalReport report, ObjectMapper objectMapper) throws IOException {
        Files.createDirectories(outputDir);
        String ts = LocalDateTime.now().format(FILE_TS);

        ObjectMapper prettyMapper = objectMapper.copy().enable(SerializationFeature.INDENT_OUTPUT);
        String json = prettyMapper.writeValueAsString(report);
        String markdown = renderMarkdown(report);

        Path jsonFile = outputDir.resolve("eval-report-" + ts + ".json");
        Path mdFile = outputDir.resolve("eval-report-" + ts + ".md");
        Files.writeString(jsonFile, json, StandardCharsets.UTF_8);
        Files.writeString(mdFile, markdown, StandardCharsets.UTF_8);

        Files.writeString(outputDir.resolve("latest-report.json"), json, StandardCharsets.UTF_8);
        Files.writeString(outputDir.resolve("latest-report.md"), markdown, StandardCharsets.UTF_8);
        return mdFile;
    }

    /**
     * 渲染人类可读的 Markdown 评测报告，明确区分「位置命中（自动）」与「根因确认（待人工核对）」。
     *
     * @param report 完整评测报告
     * @return Markdown 文本
     */
    public static String renderMarkdown(FullEvalReport report) {
        StringBuilder sb = new StringBuilder();
        sb.append("# CodePulse PR 审查真实评测报告\n\n");
        sb.append("- **生成时间**：").append(report.generatedAt()).append('\n');
        sb.append("- **主推理模型**：`").append(report.modelName()).append("`\n");
        sb.append("- **重复轮次**：").append(report.runCount()).append('\n');
        sb.append("- **评测样例数**：").append(report.selectedCaseCount())
                .append("（位置命中容差：±").append(EvalMetricsCalculator.LINE_TOLERANCE).append(" 行）\n\n");

        sb.append("> **指标口径声明**：本报告中的「位置命中」仅代表模型在标准缺陷文件的 ±")
                .append(EvalMetricsCalculator.LINE_TOLERANCE)
                .append(" 行范围内给出了告警，不代表根因分析必然正确；最终有效检出需结合下方明细表中的「模型标题与 evidence」与「预期根因」进行**人工确认**。\n\n");

        sb.append("## 1. 总览对比（多轮均值）\n\n");
        sb.append("| 模式 | 轮次 | 缺陷位置召回率 | 跨文件缺陷位置召回率 | 正常 PR 误报率 (P0/P1) | 平均缺陷数/PR | 平均耗时 (ms) | 平均工具调用 | 总失败数（已计入分母） |\n");
        sb.append("| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |\n");
        appendAggregatedRow(sb, report.diffOnly());
        appendAggregatedRow(sb, report.agent());
        sb.append('\n');

        sb.append("## 2. 逐轮明细统计\n\n");
        sb.append("| 模式 | 轮次 | 缺陷位置命中 | 跨文件位置命中 | 正常 PR 误报 | 平均缺陷数/PR | 平均耗时 (ms) | 平均工具调用 | 失败数 |\n");
        sb.append("| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |\n");
        for (EvalMetricsCalculator.RunSummary r : report.diffOnly().runs()) {
            appendRunRow(sb, r);
        }
        for (EvalMetricsCalculator.RunSummary r : report.agent().runs()) {
            appendRunRow(sb, r);
        }
        sb.append('\n');

        sb.append("## 3. 逐样例模型输出明细（供人工核对根因）\n\n");
        appendRunOutcomeDetails(sb, report.diffOnly());
        appendRunOutcomeDetails(sb, report.agent());
        return sb.toString();
    }

    private static void appendAggregatedRow(StringBuilder sb, EvalMetricsCalculator.AggregatedModeReport agg) {
        sb.append(String.format(Locale.ROOT,
                "| %s | %d | %.1f%% | %.1f%% | %.1f%% | %.2f | %.0f | %.2f | %d |\n",
                agg.mode(),
                agg.runCount(),
                agg.meanDefectRecall() * 100.0,
                agg.meanCrossFileRecall() * 100.0,
                agg.meanFalsePositiveRate() * 100.0,
                agg.meanFindingsPerPr(),
                agg.meanLatencyMs(),
                agg.meanToolCalls(),
                agg.totalFailures()));
    }

    private static void appendRunRow(StringBuilder sb, EvalMetricsCalculator.RunSummary r) {
        sb.append(String.format(Locale.ROOT,
                "| %s | #%d | %d/%d (%.1f%%) | %d/%d (%.1f%%) | %d/%d (%.1f%%) | %.2f | %.0f | %.2f | %d |\n",
                r.mode(),
                r.runIndex(),
                r.defectHits(), r.defectCases(), r.defectRecall() * 100.0,
                r.crossFileHits(), r.crossFileDefectCases(), r.crossFileRecall() * 100.0,
                r.cleanFalsePositives(), r.cleanCases(), r.falsePositiveRate() * 100.0,
                r.avgFindingsPerPr(),
                r.avgLatencyMs(),
                r.avgToolCalls(),
                r.failedCases()));
    }

    private static void appendRunOutcomeDetails(StringBuilder sb, EvalMetricsCalculator.AggregatedModeReport agg) {
        for (EvalMetricsCalculator.RunSummary run : agg.runs()) {
            sb.append("### ").append(agg.mode()).append(" — 第 ").append(run.runIndex()).append(" 轮\n\n");
            sb.append("| ID | 类型 | 跨文件 | 自动判定（位置命中/误报） | 耗时(ms) | 工具调用 | 预期根因 | 模型输出（级别、位置、标题、evidence） | 人工确认 |\n");
            sb.append("| :--- | :---: | :---: | :---: | :---: | :---: | :--- | :--- | :---: |\n");
            for (EvalMetricsCalculator.CaseOutcome o : run.outcomes()) {
                String verdict;
                if (o.failed()) {
                    verdict = "FAILED: " + escapeMd(truncate(o.errorMessage(), 120));
                } else if (o.type() == EvalDatasetLoader.CaseType.DEFECT) {
                    verdict = o.locationHit() ? "位置命中" : "未命中";
                } else {
                    verdict = o.falsePositive() ? "误报(P0/P1)" : "通过";
                }
                sb.append("| ").append(o.caseId())
                        .append(" | ").append(o.type())
                        .append(" | ").append(o.crossFile() ? "是" : "否")
                        .append(" | ").append(verdict)
                        .append(" | ").append(o.latencyMs())
                        .append(" | ").append(o.toolCallCount())
                        .append(" | ").append(escapeMd(o.expectedRootCause()))
                        .append(" | ").append(formatFindingsForTable(o.findings()))
                        .append(" | [ ] |\n");
            }
            sb.append('\n');
        }
    }

    private static String formatFindingsForTable(List<EvalMetricsCalculator.FindingSnapshot> findings) {
        if (findings == null || findings.isEmpty()) {
            return "（无告警）";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < findings.size(); i++) {
            EvalMetricsCalculator.FindingSnapshot f = findings.get(i);
            if (i > 0) {
                sb.append("<br>");
            }
            sb.append('[').append(f.severity()).append(']');
            if (f.matchedExpectedLocation()) {
                sb.append("[HIT]");
            }
            sb.append(' ').append(escapeMd(f.filePath()))
                    .append(":L").append(f.startLine()).append("-L").append(f.endLine())
                    .append(" — **").append(escapeMd(truncate(f.title(), 80))).append("**: ")
                    .append(escapeMd(truncate(f.evidence(), 180)));
        }
        return sb.toString();
    }

    private static String escapeMd(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("|", "\\|").replace("\r", " ").replace("\n", " ");
    }

    private static String truncate(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        return text.length() <= maxLen ? text : text.substring(0, maxLen) + "...";
    }

    /**
     * 完整评测报告载体（JSON 序列化根对象）。
     */
    public record FullEvalReport(
            String generatedAt,
            String modelName,
            int runCount,
            int selectedCaseCount,
            EvalMetricsCalculator.AggregatedModeReport diffOnly,
            EvalMetricsCalculator.AggregatedModeReport agent
    ) {
    }
}

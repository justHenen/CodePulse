package com.codepulse.service.eval.retrieval;

import com.codepulse.service.retrieval.RetrievedCodeCandidate;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * RAG 检索消融实验与离线 dry run 报告输出器（1B）。
 * <p>
 * 负责将五组消融运行结果（含各阶段候选快照、分阶段计时、失败与降级标记、分类与仓库汇总）
 * 以及真实仓库 6 套索引离线 dry run 统计分别写入 {@code target/eval-retrieval/} 下的 JSON 与 Markdown 文件。
 * 离线 fixture 验收报告会在显眼位置标注非真实模型成绩，严禁混淆或伪造真实评测分数。
 */
public final class RetrievalAblationReportWriter {

    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private RetrievalAblationReportWriter() {
    }

    /**
     * 将五组消融执行与指标评估结果写出为 JSON 与 Markdown 报告。
     *
     * @param outputDir      输出目录（通常为 {@code target/eval-retrieval}）
     * @param filePrefix     文件名前缀（如 {@code offline-fixture}）
     * @param executionMode  执行模式标识（如 {@code OFFLINE_FIXTURE_VERIFICATION}）
     * @param modeDisclaimer 口径与免责声明（显式声明是否真实模型成绩）
     * @param execution      原始运行轨迹
     * @param metricsByGroup 按实验组汇总的指标映射
     * @param objectMapper   Jackson 序列化器
     * @return 生成的 JSON 与 Markdown 路径
     */
    public static WrittenReportPaths writeAblationReport(
            Path outputDir,
            String filePrefix,
            String executionMode,
            String modeDisclaimer,
            RetrievalAblationRunner.AblationExecutionResult execution,
            Map<RetrievalAblationGroup, RetrievalEvalMetrics.GroupMetricsReport> metricsByGroup,
            ObjectMapper objectMapper) throws IOException {
        Files.createDirectories(outputDir);
        String generatedAt = LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        String ts = LocalDateTime.now().format(FILE_TS);

        Map<RetrievalAblationGroup, List<QueryRunSnapshot>> traceSnapshots = new LinkedHashMap<>();
        for (Map.Entry<RetrievalAblationGroup, List<RetrievalAblationRunner.QueryGroupRun>> entry
                : execution.runsByGroup().entrySet()) {
            List<QueryRunSnapshot> snaps = entry.getValue().stream()
                    .map(RetrievalAblationReportWriter::toSnapshot)
                    .toList();
            traceSnapshots.put(entry.getKey(), snaps);
        }

        AblationReportPayload payload = new AblationReportPayload(
                generatedAt,
                executionMode,
                modeDisclaimer,
                execution.hyperParams(),
                execution.selectedQuestions().size(),
                execution.selectedGroups(),
                metricsByGroup,
                traceSnapshots
        );

        ObjectMapper pretty = objectMapper.copy().enable(SerializationFeature.INDENT_OUTPUT);
        String json = pretty.writeValueAsString(payload);
        String md = renderAblationMarkdown(payload);

        Path jsonLatest = outputDir.resolve(filePrefix + "-latest.json");
        Path mdLatest = outputDir.resolve(filePrefix + "-latest.md");
        Path jsonArchived = outputDir.resolve(filePrefix + "-" + ts + ".json");
        Path mdArchived = outputDir.resolve(filePrefix + "-" + ts + ".md");

        Files.writeString(jsonLatest, json, StandardCharsets.UTF_8);
        Files.writeString(mdLatest, md, StandardCharsets.UTF_8);
        Files.writeString(jsonArchived, json, StandardCharsets.UTF_8);
        Files.writeString(mdArchived, md, StandardCharsets.UTF_8);
        return new WrittenReportPaths(jsonLatest, mdLatest, jsonArchived, mdArchived);
    }

    /**
     * 将真实仓库离线 dry run 统计报告写出为 JSON 与 Markdown 文件。
     *
     * @param outputDir    输出目录（通常为 {@code target/eval-retrieval}）
     * @param report       dry run 统计报告对象
     * @param objectMapper Jackson 序列化器
     * @return 生成的 JSON 与 Markdown 路径
     */
    public static WrittenReportPaths writeDryRunReport(Path outputDir,
                                                       RealRepoDryRunExecutor.DryRunReport report,
                                                       ObjectMapper objectMapper) throws IOException {
        Files.createDirectories(outputDir);
        String ts = LocalDateTime.now().format(FILE_TS);
        ObjectMapper pretty = objectMapper.copy().enable(SerializationFeature.INDENT_OUTPUT);
        String json = pretty.writeValueAsString(report);
        String md = renderDryRunMarkdown(report);

        Path jsonLatest = outputDir.resolve("dry-run-latest.json");
        Path mdLatest = outputDir.resolve("dry-run-latest.md");
        Path jsonArchived = outputDir.resolve("dry-run-" + ts + ".json");
        Path mdArchived = outputDir.resolve("dry-run-" + ts + ".md");

        Files.writeString(jsonLatest, json, StandardCharsets.UTF_8);
        Files.writeString(mdLatest, md, StandardCharsets.UTF_8);
        Files.writeString(jsonArchived, json, StandardCharsets.UTF_8);
        Files.writeString(mdArchived, md, StandardCharsets.UTF_8);
        return new WrittenReportPaths(jsonLatest, mdLatest, jsonArchived, mdArchived);
    }

    /**
     * 渲染五组消融 Markdown 报告。
     */
    public static String renderAblationMarkdown(AblationReportPayload report) {
        StringBuilder sb = new StringBuilder();
        sb.append("# CodePulse RAG 检索消融实验报告\n\n");
        sb.append("- **生成时间**：").append(report.generatedAt()).append('\n');
        sb.append("- **执行模式**：`").append(report.executionMode()).append("`\n");
        sb.append("- **固定超参**：vectorTopK=").append(report.hyperParams().vectorTopK())
                .append(" / keywordTopK=").append(report.hyperParams().keywordTopK())
                .append(" / rrfK=").append(report.hyperParams().rrfK())
                .append(" / rerankLimit=").append(report.hyperParams().rerankCandidateLimit())
                .append(" / finalTopK=").append(report.hyperParams().finalTopK()).append('\n');
        sb.append("- **筛选题目数**：").append(report.selectedQuestionCount()).append('\n');
        sb.append("- **口径声明**：").append(report.modeDisclaimer()).append("\n\n");

        sb.append("## 1. 五组总体指标对比\n\n");
        sb.append("| 实验组 | 题目数 | Hit@5 | 宏 Recall@5（证据去重） | MRR@5 | P50(ms) | P95(ms) | 失败数（计入分母） | 降级数 | 跨版本拦截数 |\n");
        sb.append("| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |\n");
        for (RetrievalAblationGroup group : report.selectedGroups()) {
            RetrievalEvalMetrics.GroupMetricsReport gm = report.metricsByGroup().get(group);
            if (gm == null) {
                continue;
            }
            RetrievalEvalMetrics.SliceMetrics s = gm.overall();
            sb.append(String.format(Locale.ROOT,
                    "| %s | %d | %.2f%% | %.2f%% | %.4f | %d | %d | %d | %d | %d |\n",
                    group.displayName(),
                    s.totalQueries(),
                    s.hitAt5() * 100.0d,
                    s.macroRecallAt5() * 100.0d,
                    s.mrrAt5(),
                    s.p50LatencyMs(),
                    s.p95LatencyMs(),
                    s.failedQueries(),
                    s.degradedQueries(),
                    s.totalCrossScopeFiltered()));
        }
        sb.append('\n');

        sb.append("## 2. 按题型分类指标明细\n\n");
        sb.append("| 实验组 | 题型分类 | 题目数 | Hit@5 | 宏 Recall@5 | MRR@5 | 失败数 | 降级数 |\n");
        sb.append("| :--- | :--- | :---: | :---: | :---: | :---: | :---: | :---: |\n");
        for (RetrievalAblationGroup group : report.selectedGroups()) {
            RetrievalEvalMetrics.GroupMetricsReport gm = report.metricsByGroup().get(group);
            if (gm == null) {
                continue;
            }
            for (Map.Entry<RetrievalEvalDataset.QuestionCategory, RetrievalEvalMetrics.SliceMetrics> ce : gm.byCategory().entrySet()) {
                RetrievalEvalMetrics.SliceMetrics s = ce.getValue();
                sb.append(String.format(Locale.ROOT,
                        "| %s | %s | %d | %.2f%% | %.2f%% | %.4f | %d | %d |\n",
                        group.shortCode(),
                        ce.getKey().displayName(),
                        s.totalQueries(),
                        s.hitAt5() * 100.0d,
                        s.macroRecallAt5() * 100.0d,
                        s.mrrAt5(),
                        s.failedQueries(),
                        s.degradedQueries()));
            }
        }
        sb.append('\n');

        sb.append("## 3. 按仓库指标明细\n\n");
        sb.append("| 实验组 | 仓库 | 题目数 | Hit@5 | 宏 Recall@5 | MRR@5 | P50(ms) | P95(ms) |\n");
        sb.append("| :--- | :--- | :---: | :---: | :---: | :---: | :---: | :---: |\n");
        for (RetrievalAblationGroup group : report.selectedGroups()) {
            RetrievalEvalMetrics.GroupMetricsReport gm = report.metricsByGroup().get(group);
            if (gm == null) {
                continue;
            }
            for (Map.Entry<String, RetrievalEvalMetrics.SliceMetrics> re : gm.byRepo().entrySet()) {
                RetrievalEvalMetrics.SliceMetrics s = re.getValue();
                sb.append(String.format(Locale.ROOT,
                        "| %s | %s | %d | %.2f%% | %.2f%% | %.4f | %d | %d |\n",
                        group.shortCode(),
                        re.getKey(),
                        s.totalQueries(),
                        s.hitAt5() * 100.0d,
                        s.macroRecallAt5() * 100.0d,
                        s.mrrAt5(),
                        s.p50LatencyMs(),
                        s.p95LatencyMs()));
            }
        }
        sb.append('\n');

        sb.append("## 4. 逐题阶段候选计数、计时与异常/降级明细\n\n");
        sb.append("| 组 | 题号 | 分类 | Vec | Kw | RRF | Rerank | Final | 总耗时(ms) | 状态 | 备注 |\n");
        sb.append("| :---: | :--- | :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :--- |\n");
        for (RetrievalAblationGroup group : report.selectedGroups()) {
            List<QueryRunSnapshot> snaps = report.traceByGroup().getOrDefault(group, List.of());
            for (QueryRunSnapshot snap : snaps) {
                String status = snap.failed() ? "FAILED" : (snap.degraded() ? "DEGRADED" : "OK");
                sb.append(String.format(Locale.ROOT,
                        "| %s | %s | %s | %d | %d | %d | %d | %d | %d | %s | %s |\n",
                        group.shortCode(),
                        snap.questionId(),
                        snap.category().displayName(),
                        snap.vectorCandidates().size(),
                        snap.keywordCandidates().size(),
                        snap.rrfCandidates().size(),
                        snap.rerankCandidates().size(),
                        snap.finalCandidates().size(),
                        snap.timingsMs().totalMs(),
                        status,
                        escapeMd(snap.failureReason())));
            }
        }
        return sb.toString();
    }

    /**
     * 渲染真实仓库离线 dry run Markdown 报告。
     */
    public static String renderDryRunMarkdown(RealRepoDryRunExecutor.DryRunReport report) {
        StringBuilder sb = new StringBuilder();
        sb.append("# CodePulse RAG 检索消融真实仓库离线 Dry Run 报告\n\n");
        sb.append("- **生成时间**：").append(report.generatedAt()).append('\n');
        sb.append("- **执行模式**：`").append(report.executionMode()).append("`（纯本地 JGit 只读历史树，零 API 调用、零建库）\n");
        sb.append("- **统计范围**：").append(report.repositoryCount()).append(" 个仓库、")
                .append(report.totalMainJavaFiles()).append(" 个主源码 Java 文件（`src/main/java/.../*.java`）、")
                .append(report.indexCount()).append(" 套索引（每仓通用行窗 + Java AST 各 1 套）\n");
        sb.append("- **Embedding 输入口径**：实际调用 `ParsedCodeChunk#buildEmbeddingText(")
                .append(report.embeddingMaxChars()).append(")`，批次大小 `embeddingBatchSize = ")
                .append(report.embeddingBatchSize()).append("`\n");
        sb.append("- **Rerank 文档口径**：实际调用 `RetrievedCodeCandidate#buildRerankDocument(")
                .append(report.rerankMaxDocChars()).append(")`\n");
        sb.append("- **Token 估算口径**：").append(report.tokenEstimationFormulaNote()).append('\n');
        sb.append("- **模型计费说明**：").append(report.pricingNote()).append("\n\n");

        sb.append("## 1. 6 套索引真实切片与 Embedding 输入统计\n\n");
        sb.append("| 仓库 | Commit | 切分策略 | 主源码 Java 数 | AST 回退数 | 切片总数 | 切片行数 (min/avg/P50/P95/max) | buildEmbeddingText(4000) 总字符 | 截断(>4000) 切片 | 估算 Token (char/3.5 / char/4.0 / 词法×1.15) | Embedding 批次数 (16/批) |\n");
        sb.append("| :--- | :---: | :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |\n");
        for (RealRepoDryRunExecutor.IndexBuildStats idx : report.indexes()) {
            RealRepoDryRunExecutor.LengthDistribution ld = idx.chunkLineLength();
            RealRepoDryRunExecutor.TokenEstimate te = idx.estimatedEmbeddingTokens();
            sb.append(String.format(Locale.ROOT,
                    "| %s | `%s` | %s | %d | %d | %d | %d / %.1f / %d / %d / %d | %,d | %d | %,d / %,d / %,d | %d |\n",
                    idx.repoKey(),
                    idx.commitSha().substring(0, 8),
                    idx.strategy().displayName(),
                    idx.mainJavaFileCount(),
                    idx.astFallbackFileCount(),
                    idx.chunkCount(),
                    ld.min(), ld.avg(), ld.p50(), ld.p95(), ld.max(),
                    idx.totalEmbeddingChars(),
                    idx.truncatedEmbeddingChunks(),
                    te.charDiv3_5(), te.charDiv4_0(), te.lexicalSubword(),
                    idx.embeddingBatches()));
        }
        sb.append('\n');

        sb.append("## 2. 按切分策略汇总与 6 套索引总量\n\n");
        sb.append("| 汇总维度 | 主源码 Java 数 | AST 回退文件 | 切片总数 | buildEmbeddingText(4000) 总字符 | 截断(>4000) 数 | 估算 Token (char/3.5 / char/4.0 / 词法×1.15) | Embedding 批次数 |\n");
        sb.append("| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: |\n");
        appendRollupRow(sb, "通用行窗 3 套索引（A 组）", report.genericLineRollup());
        appendRollupRow(sb, "Java AST 3 套索引（B/C/D/E 共享）", report.javaAstRollup());
        sb.append(String.format(Locale.ROOT,
                "| **6 套索引合计** | **%d** | **%d** | **%d** | **%,d** | **%d** | **%,d / %,d / %,d** | **%d** |\n\n",
                report.totalMainJavaFiles(),
                report.javaAstRollup().totalAstFallbackFiles(),
                report.totalChunksAll6Indexes(),
                report.totalEmbeddingCharsAll6Indexes(),
                report.genericLineRollup().totalTruncatedChunks() + report.javaAstRollup().totalTruncatedChunks(),
                report.totalEmbeddingTokensAll6Indexes().charDiv3_5(),
                report.totalEmbeddingTokensAll6Indexes().charDiv4_0(),
                report.totalEmbeddingTokensAll6Indexes().lexicalSubword(),
                report.totalEmbeddingBatchesAll6Indexes()));

        RealRepoDryRunExecutor.QueryCallVolumeStats qv = report.queryCallVolume();
        sb.append("## 3. 60 题五组查询与重排调用量估算（20/20/k60/15/5）\n\n");
        sb.append("- **60 道唯一问题总字符**：").append(qv.uniqueQueryTotalChars())
                .append("（估算 Token：").append(qv.uniqueQueryTokens().charDiv3_5())
                .append(" / ").append(qv.uniqueQueryTokens().charDiv4_0())
                .append(" / ").append(qv.uniqueQueryTokens().lexicalSubword()).append("）\n");
        sb.append("- **查询 Embedding 调用量**：各组独立跑共 **").append(qv.independentQueryEmbeddingCalls())
                .append("** 次；跨组复用 60 题查询向量时仅 **").append(qv.sharedQueryEmbeddingCalls()).append("** 次\n");
        sb.append("- **Qdrant 向量检索总调用**：").append(qv.totalVectorSearchCalls()).append(" 次\n");
        sb.append("- **MySQL 关键词检索总调用**：").append(qv.totalKeywordSearchCalls()).append(" 次\n");
        sb.append("- **Rerank API 总调用（仅 E 组）**：").append(qv.totalRerankApiCalls())
                .append(" 次，最大候选文档对数 ").append(qv.totalMaxRerankDocPairs())
                .append(" 对（估算 Rerank 总输入字符约 ").append(String.format(Locale.ROOT, "%,d", qv.estimatedRerankInputChars()))
                .append("，估算 Token 约 ").append(String.format(Locale.ROOT, "%,d", qv.estimatedRerankTokens().charDiv3_5()))
                .append(" / ").append(String.format(Locale.ROOT, "%,d", qv.estimatedRerankTokens().charDiv4_0()))
                .append("）\n\n");

        sb.append("| 实验组 | Query Embedding 调用 | Qdrant 向量查询 | 关键词检索 | Rerank API 调用 | 最大 Rerank 文档对数 |\n");
        sb.append("| :--- | :---: | :---: | :---: | :---: | :---: |\n");
        for (RealRepoDryRunExecutor.GroupCallEstimate g : qv.perGroup()) {
            sb.append(String.format(Locale.ROOT,
                    "| %s | %d | %d | %d | %d | %d |\n",
                    g.group().displayName(),
                    g.queryEmbeddingCalls(),
                    g.vectorSearchCalls(),
                    g.keywordSearchCalls(),
                    g.rerankApiCalls(),
                    g.maxRerankDocPairs()));
        }
        return sb.toString();
    }

    private static void appendRollupRow(StringBuilder sb, String label, RealRepoDryRunExecutor.StrategyRollup r) {
        RealRepoDryRunExecutor.TokenEstimate te = r.estimatedEmbeddingTokens();
        sb.append(String.format(Locale.ROOT,
                "| %s | %d | %d | %d | %,d | %d | %,d / %,d / %,d | %d |\n",
                label,
                r.totalMainJavaFiles(),
                r.totalAstFallbackFiles(),
                r.totalChunks(),
                r.totalEmbeddingChars(),
                r.totalTruncatedChunks(),
                te.charDiv3_5(), te.charDiv4_0(), te.lexicalSubword(),
                r.totalEmbeddingBatches()));
    }

    private static QueryRunSnapshot toSnapshot(RetrievalAblationRunner.QueryGroupRun run) {
        return new QueryRunSnapshot(
                run.group(),
                run.questionId(),
                run.repoKey(),
                run.repoId(),
                run.commitSha(),
                run.category(),
                toCandidateSnapshots(run.vectorCandidates()),
                toCandidateSnapshots(run.keywordCandidates()),
                toCandidateSnapshots(run.rrfCandidates()),
                toCandidateSnapshots(run.rerankCandidates()),
                toCandidateSnapshots(run.finalCandidates()),
                run.timingsMs(),
                run.failed(),
                run.degraded(),
                run.vectorFailed(),
                run.keywordFailed(),
                run.rerankDegraded(),
                run.failureReason(),
                run.crossScopeFilteredCount()
        );
    }

    private static List<CandidateSnapshot> toCandidateSnapshots(List<RetrievedCodeCandidate> list) {
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        List<CandidateSnapshot> out = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            RetrievedCodeCandidate c = list.get(i);
            out.add(new CandidateSnapshot(
                    i + 1,
                    c.getPointId(),
                    c.getRepoId(),
                    c.getCommitSha(),
                    c.getFilePath(),
                    c.getSymbolName(),
                    c.getStartLine(),
                    c.getEndLine(),
                    c.getVectorScore(),
                    c.getKeywordScore(),
                    c.getRrfScore(),
                    c.getRerankScore(),
                    c.getRecallSources() == null ? List.of() : List.copyOf(c.getRecallSources())
            ));
        }
        return List.copyOf(out);
    }

    private static String escapeMd(String raw) {
        if (raw == null || raw.isBlank()) {
            return "-";
        }
        return raw.replace("|", "\\|").replace("\r", " ").replace("\n", " ");
    }

    /**
     * 写出的报告文件路径集合。
     */
    public record WrittenReportPaths(
            Path latestJson,
            Path latestMarkdown,
            Path archivedJson,
            Path archivedMarkdown
    ) {
    }

    /**
     * 候选切片轻量报告快照（不含整段源码正文，保留完整定位与各路得分供复盘）。
     */
    public record CandidateSnapshot(
            int rank,
            String pointId,
            Long repoId,
            String commitSha,
            String filePath,
            String symbolName,
            int startLine,
            int endLine,
            Double vectorScore,
            Double keywordScore,
            double rrfScore,
            Double rerankScore,
            List<String> recallSources
    ) {
    }

    /**
     * 单题单组执行轨迹报告快照。
     */
    public record QueryRunSnapshot(
            RetrievalAblationGroup group,
            String questionId,
            String repoKey,
            Long repoId,
            String commitSha,
            RetrievalEvalDataset.QuestionCategory category,
            List<CandidateSnapshot> vectorCandidates,
            List<CandidateSnapshot> keywordCandidates,
            List<CandidateSnapshot> rrfCandidates,
            List<CandidateSnapshot> rerankCandidates,
            List<CandidateSnapshot> finalCandidates,
            RetrievalAblationRunner.StageTimingsMs timingsMs,
            boolean failed,
            boolean degraded,
            boolean vectorFailed,
            boolean keywordFailed,
            boolean rerankDegraded,
            String failureReason,
            int crossScopeFilteredCount
    ) {
    }

    /**
     * 五组消融实验 JSON 报告根载体。
     */
    public record AblationReportPayload(
            String generatedAt,
            String executionMode,
            String modeDisclaimer,
            RetrievalAblationRunner.AblationHyperParams hyperParams,
            int selectedQuestionCount,
            List<RetrievalAblationGroup> selectedGroups,
            Map<RetrievalAblationGroup, RetrievalEvalMetrics.GroupMetricsReport> metricsByGroup,
            Map<RetrievalAblationGroup, List<QueryRunSnapshot>> traceByGroup
    ) {
    }
}

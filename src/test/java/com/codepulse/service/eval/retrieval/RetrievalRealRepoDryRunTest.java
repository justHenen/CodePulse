package com.codepulse.service.eval.retrieval;

import com.codepulse.service.parser.GenericCodeSplitter;
import com.codepulse.service.parser.JavaAstCodeParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 1B 离线 dry run 统计计算单测与真实仓库 6 套索引可复跑 dry run 入口。
 * <p>
 * 默认单测不依赖本地 {@code work/eval/} 目录，在无本地克隆仓环境下也可完整通过；
 * 显式传入 {@code -Dcodepulse.retrieval.eval.dryRun=true} 时通过 JGit 只读扫描
 * {@code work/eval/} 下 3 个固定 Commit 的主源码 Java 文件并输出 JSON / Markdown 报告到
 * {@code target/eval-retrieval/}。
 */
class RetrievalRealRepoDryRunTest {

    private static final Path DEFAULT_OUTPUT_DIR = Path.of("target/eval-retrieval");

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final RealRepoDryRunExecutor executor =
            new RealRepoDryRunExecutor(new JavaAstCodeParser(), new GenericCodeSplitter());

    @Test
    void shouldCalculateStatsTruncationTokensBatchesAndWriteReportsOffline(@TempDir Path tempDir) throws Exception {
        RetrievalEvalDataset.DatasetDocument dataset = RetrievalEvalDataset.load(objectMapper);

        // 构造超过 4000 字符的合成 Java 类，验证 buildEmbeddingText(4000) 截断统计与 6 套索引汇总逻辑
        StringBuilder longBody = new StringBuilder("package sample;\npublic class LongSample {\n    public String work() {\n");
        for (int i = 0; i < 95; i++) {
            longBody.append("        String line").append(i).append(" = \"padding_content_for_dry_run_truncation_check_0123456789\";\n");
        }
        longBody.append("        return \"done\";\n    }\n}\n");
        String longSource = longBody.toString();

        Map<String, List<GitTreeSourceLoader.LoadedSourceFile>> syntheticByRepo = new LinkedHashMap<>();
        for (RetrievalEvalDataset.RepoTarget repo : dataset.repositories()) {
            syntheticByRepo.put(repo.repoKey(), List.of(
                    new GitTreeSourceLoader.LoadedSourceFile(
                            "src/main/java/sample/LongSample.java",
                            longSource,
                            longSource.split("\n", -1).length,
                            longSource.getBytes(StandardCharsets.UTF_8).length
                    )
            ));
        }

        RealRepoDryRunExecutor.DryRunReport report = executor.analyzeLoadedSources(
                dataset, syntheticByRepo, "OFFLINE_SYNTHETIC_UNIT_TEST");

        assertThat(report.repositoryCount()).isEqualTo(3);
        assertThat(report.indexCount()).isEqualTo(6);
        assertThat(report.totalMainJavaFiles()).isEqualTo(3);
        assertThat(report.embeddingMaxChars()).isEqualTo(4000);
        assertThat(report.embeddingBatchSize()).isEqualTo(16);
        assertThat(report.totalChunksAll6Indexes()).isGreaterThan(0);
        assertThat(report.javaAstRollup().totalTruncatedChunks()).isGreaterThan(0);
        assertThat(report.indexes())
                .allSatisfy(idx -> assertThat(idx.embeddingInputCharLength().max()).isLessThanOrEqualTo(4000));
        assertThat(report.queryCallVolume().totalQuestions()).isEqualTo(60);
        assertThat(report.queryCallVolume().sharedQueryEmbeddingCalls()).isEqualTo(60);
        assertThat(report.queryCallVolume().independentQueryEmbeddingCalls()).isEqualTo(240);
        assertThat(report.queryCallVolume().totalRerankApiCalls()).isEqualTo(60);
        assertThat(report.queryCallVolume().totalMaxRerankDocPairs()).isEqualTo(900);

        RetrievalAblationReportWriter.WrittenReportPaths written =
                RetrievalAblationReportWriter.writeDryRunReport(tempDir, report, objectMapper);
        assertThat(written.latestJson()).exists();
        assertThat(written.latestMarkdown()).exists();

        JsonNode json = objectMapper.readTree(Files.readString(written.latestJson(), StandardCharsets.UTF_8));
        assertThat(json.path("indexCount").asInt()).isEqualTo(6);
        assertThat(json.path("indexes").size()).isEqualTo(6);
        String md = Files.readString(written.latestMarkdown(), StandardCharsets.UTF_8);
        assertThat(md).contains("6 套索引真实切片与 Embedding 输入统计");
        assertThat(md).contains("BAAI/bge-m3");
    }

    @Test
    @EnabledIfSystemProperty(named = "codepulse.retrieval.eval.dryRun", matches = "true")
    void shouldRunRealRepoOfflineDryRunAndWriteTargetReports() throws Exception {
        RetrievalEvalDataset.DatasetDocument dataset = RetrievalEvalDataset.load(objectMapper);
        for (RetrievalEvalDataset.RepoTarget repo : dataset.repositories()) {
            Path repoDir = Path.of(repo.localDir());
            assertThat(GitTreeSourceLoader.isLocalGitRepoAvailable(repoDir))
                    .as("显式执行真实仓库 dry run 时本地仓库必须存在: %s", repoDir.toAbsolutePath())
                    .isTrue();
        }

        RealRepoDryRunExecutor.DryRunReport report = executor.executeFromLocalRepos(dataset);

        assertThat(report.repositoryCount()).isEqualTo(3);
        assertThat(report.indexCount()).isEqualTo(6);
        assertThat(report.totalMainJavaFiles()).isPositive();
        assertThat(report.genericLineRollup().totalChunks()).isPositive();
        assertThat(report.javaAstRollup().totalChunks()).isPositive();
        assertThat(report.totalEmbeddingBatchesAll6Indexes()).isPositive();
        assertThat(report.indexes())
                .allSatisfy(idx -> assertThat(idx.embeddingInputCharLength().max()).isLessThanOrEqualTo(4000));

        RetrievalAblationReportWriter.WrittenReportPaths written =
                RetrievalAblationReportWriter.writeDryRunReport(DEFAULT_OUTPUT_DIR, report, objectMapper);
        assertThat(written.latestJson()).exists();
        assertThat(written.latestMarkdown()).exists();

        System.out.println("=== REAL REPO OFFLINE DRY RUN SUMMARY ===");
        System.out.println("Main Java files: " + report.totalMainJavaFiles());
        System.out.println("GenericLine (80/15) chunks: " + report.genericLineRollup().totalChunks()
                + ", batches: " + report.genericLineRollup().totalEmbeddingBatches()
                + ", chars: " + report.genericLineRollup().totalEmbeddingChars());
        System.out.println("Java AST (with fallback=" + report.javaAstRollup().totalAstFallbackFiles() + ") chunks: "
                + report.javaAstRollup().totalChunks()
                + ", batches: " + report.javaAstRollup().totalEmbeddingBatches()
                + ", chars: " + report.javaAstRollup().totalEmbeddingChars());
        System.out.println("Total 6-index chunks: " + report.totalChunksAll6Indexes()
                + ", total batches: " + report.totalEmbeddingBatchesAll6Indexes()
                + ", total chars: " + report.totalEmbeddingCharsAll6Indexes());
        System.out.println("Reports written to: " + written.latestJson() + " and " + written.latestMarkdown());
    }
}

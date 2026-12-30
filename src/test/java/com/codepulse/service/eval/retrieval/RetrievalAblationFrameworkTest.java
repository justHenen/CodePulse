package com.codepulse.service.eval.retrieval;

import com.codepulse.service.parser.GenericCodeSplitter;
import com.codepulse.service.parser.JavaAstCodeParser;
import com.codepulse.service.parser.ParsedCodeChunk;
import com.codepulse.service.retrieval.KeywordSymbolRetriever;
import com.codepulse.service.retrieval.RetrievedCodeCandidate;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 1B 五组（A-E）消融框架离线端到端执行、独立选择、失败/降级、跨版本防御与报告输出验收测试。
 * <p>
 * 全程不依赖网络、外部 API、数据库或本地 {@code work/eval/} 目录；复用生产 {@link GenericCodeSplitter}、
 * {@link JavaAstCodeParser}、{@link KeywordSymbolRetriever} 与 {@code RrfFusion}，
 * 并显式声明离线 fixture 验证口径，不伪造真实模型成绩。
 */
class RetrievalAblationFrameworkTest {

    private static final String COMMIT_V1 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String COMMIT_V2 = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final JavaAstCodeParser javaAstCodeParser = new JavaAstCodeParser();
    private final GenericCodeSplitter genericCodeSplitter = new GenericCodeSplitter();

    @Test
    void shouldExecuteAllFiveGroupsOfflineRetainStagesAndWriteReports(@TempDir Path tempDir) throws Exception {
        OfflineMiniFixture fixture = buildMiniFixture();
        RetrievalAblationRunner runner = new RetrievalAblationRunner(
                fixture.vectorFixture(),
                new RetrievalAblationPorts.RealKeywordSearchAdapter(fixture.keywordRetriever()),
                new RetrievalAblationPorts.OfflineRerankFixture(),
                RetrievalAblationRunner.AblationHyperParams.standard()
        );

        // 1. 全量五组执行
        RetrievalAblationRunner.AblationExecutionResult execution =
                runner.run(fixture.dataset(), RetrievalAblationRunner.RunSelection.all());

        assertThat(execution.selectedGroups()).containsExactly(
                RetrievalAblationGroup.A_GENERIC_VECTOR,
                RetrievalAblationGroup.B_AST_VECTOR,
                RetrievalAblationGroup.C_AST_KEYWORD,
                RetrievalAblationGroup.D_AST_RRF,
                RetrievalAblationGroup.E_AST_RRF_RERANK
        );
        assertThat(execution.selectedQuestions()).hasSize(3);

        // 校验各组保留阶段候选与固定超参边界
        for (RetrievalAblationRunner.QueryGroupRun runA : execution.runsByGroup().get(RetrievalAblationGroup.A_GENERIC_VECTOR)) {
            assertThat(runA.failed()).isFalse();
            assertThat(runA.vectorCandidates()).isNotEmpty();
            assertThat(runA.keywordCandidates()).isEmpty();
            assertThat(runA.rrfCandidates()).isEmpty();
            assertThat(runA.rerankCandidates()).isEmpty();
            assertThat(runA.finalCandidates().size()).isLessThanOrEqualTo(5);
        }
        for (RetrievalAblationRunner.QueryGroupRun runC : execution.runsByGroup().get(RetrievalAblationGroup.C_AST_KEYWORD)) {
            assertThat(runC.failed()).isFalse();
            assertThat(runC.vectorCandidates()).isEmpty();
            assertThat(runC.keywordCandidates()).isNotEmpty();
            assertThat(runC.finalCandidates().size()).isLessThanOrEqualTo(5);
        }
        for (RetrievalAblationRunner.QueryGroupRun runD : execution.runsByGroup().get(RetrievalAblationGroup.D_AST_RRF)) {
            assertThat(runD.failed()).isFalse();
            assertThat(runD.rrfCandidates()).isNotEmpty();
            assertThat(runD.rrfCandidates().size()).isLessThanOrEqualTo(15);
            assertThat(runD.rerankCandidates()).isEmpty();
            assertThat(runD.finalCandidates().size()).isLessThanOrEqualTo(5);
        }
        for (RetrievalAblationRunner.QueryGroupRun runE : execution.runsByGroup().get(RetrievalAblationGroup.E_AST_RRF_RERANK)) {
            assertThat(runE.failed()).isFalse();
            assertThat(runE.vectorCandidates()).isNotEmpty();
            assertThat(runE.keywordCandidates()).isNotEmpty();
            assertThat(runE.rrfCandidates()).isNotEmpty();
            assertThat(runE.rerankCandidates()).isNotEmpty();
            assertThat(runE.finalCandidates().size()).isLessThanOrEqualTo(5);
            assertThat(runE.finalCandidates().get(0).getRerankScore()).isNotNull();
            assertThat(runE.timingsMs().totalMs()).isGreaterThanOrEqualTo(0L);
        }

        Map<RetrievalAblationGroup, RetrievalEvalMetrics.GroupMetricsReport> metrics =
                RetrievalEvalMetrics.evaluateAll(execution);
        assertThat(metrics).hasSize(5);

        // 2. 写出离线验收报告（显式标注非真实模型成绩），分别写入临时目录与 target/eval-retrieval/
        String disclaimer = "本报告由离线合成 fixture 验收测试生成，仅用于验证五组编排、指标口径与报告结构，严禁作为真实模型评测成绩引用。";
        RetrievalAblationReportWriter.WrittenReportPaths written = RetrievalAblationReportWriter.writeAblationReport(
                tempDir,
                "offline-fixture",
                "OFFLINE_FIXTURE_VERIFICATION",
                disclaimer,
                execution,
                metrics,
                objectMapper
        );
        assertThat(written.latestJson()).exists();
        assertThat(written.latestMarkdown()).exists();

        String md = Files.readString(written.latestMarkdown(), StandardCharsets.UTF_8);
        assertThat(md).contains("OFFLINE_FIXTURE_VERIFICATION");
        assertThat(md).contains("严禁作为真实模型评测成绩引用");
        assertThat(md).contains("A: 通用行窗(80/15)+向量");
        assertThat(md).contains("E: D+Rerank精排");

        JsonNode json = objectMapper.readTree(Files.readString(written.latestJson(), StandardCharsets.UTF_8));
        assertThat(json.path("executionMode").asText()).isEqualTo("OFFLINE_FIXTURE_VERIFICATION");
        assertThat(json.path("selectedQuestionCount").asInt()).isEqualTo(3);
        assertThat(json.path("traceByGroup").path("E_AST_RRF_RERANK").size()).isEqualTo(3);
    }

    @Test
    void shouldSupportIndependentSelectionByRepoQuestionAndGroup() {
        OfflineMiniFixture fixture = buildMiniFixture();
        RetrievalAblationRunner runner = new RetrievalAblationRunner(
                fixture.vectorFixture(),
                new RetrievalAblationPorts.RealKeywordSearchAdapter(fixture.keywordRetriever()),
                new RetrievalAblationPorts.OfflineRerankFixture(),
                RetrievalAblationRunner.AblationHyperParams.standard()
        );

        RetrievalAblationRunner.RunSelection selection = new RetrievalAblationRunner.RunSelection(
                Set.of("demo/alpha"),
                Set.of("DEMO-02"),
                List.of(RetrievalAblationGroup.B_AST_VECTOR, RetrievalAblationGroup.D_AST_RRF)
        );
        RetrievalAblationRunner.AblationExecutionResult result = runner.run(fixture.dataset(), selection);

        assertThat(result.selectedGroups()).containsExactly(
                RetrievalAblationGroup.B_AST_VECTOR,
                RetrievalAblationGroup.D_AST_RRF
        );
        assertThat(result.selectedQuestions()).extracting(RetrievalEvalDataset.EvalQuestion::id)
                .containsExactly("DEMO-02");
        assertThat(result.runsByGroup().keySet()).containsExactly(
                RetrievalAblationGroup.B_AST_VECTOR,
                RetrievalAblationGroup.D_AST_RRF
        );
        assertThat(result.runsByGroup().get(RetrievalAblationGroup.D_AST_RRF)).hasSize(1);
    }

    @Test
    void shouldTrackFailureDegradationAndDefensiveCrossVersionIsolation() {
        OfflineMiniFixture fixture = buildMiniFixture();
        RetrievalEvalDataset.RepoTarget repo = fixture.dataset().repositories().get(0);
        RetrievalEvalDataset.EvalQuestion question = fixture.dataset().questions().get(0);

        // 1. E 组 Rerank 抛异常 -> 平滑降级为 RRF Top-5，保留 degraded=true & rerankDegraded=true
        RetrievalAblationRunner rerankFailingRunner = new RetrievalAblationRunner(
                fixture.vectorFixture(),
                new RetrievalAblationPorts.RealKeywordSearchAdapter(fixture.keywordRetriever()),
                (q, candidates, topN) -> {
                    throw new IllegalStateException("simulated rerank timeout");
                },
                RetrievalAblationRunner.AblationHyperParams.standard()
        );
        RetrievalAblationRunner.QueryGroupRun degradedE =
                rerankFailingRunner.executeSingle(RetrievalAblationGroup.E_AST_RRF_RERANK, repo, question);
        assertThat(degradedE.failed()).isFalse();
        assertThat(degradedE.degraded()).isTrue();
        assertThat(degradedE.rerankDegraded()).isTrue();
        assertThat(degradedE.failureReason()).contains("RERANK_DEGRADED");
        assertThat(degradedE.finalCandidates()).isNotEmpty();

        // 2. D 组单路失败（向量抛异常，关键词正常）-> 降级继续返回关键词结果
        RetrievalAblationRunner vectorFailingRunner = new RetrievalAblationRunner(
                (s, r, c, q, k, l) -> {
                    throw new IllegalStateException("simulated qdrant 502");
                },
                new RetrievalAblationPorts.RealKeywordSearchAdapter(fixture.keywordRetriever()),
                new RetrievalAblationPorts.OfflineRerankFixture(),
                RetrievalAblationRunner.AblationHyperParams.standard()
        );
        RetrievalAblationRunner.QueryGroupRun failedB =
                vectorFailingRunner.executeSingle(RetrievalAblationGroup.B_AST_VECTOR, repo, question);
        assertThat(failedB.failed()).isTrue();
        assertThat(failedB.vectorFailed()).isTrue();
        assertThat(failedB.finalCandidates()).isEmpty();

        RetrievalAblationRunner.QueryGroupRun degradedD =
                vectorFailingRunner.executeSingle(RetrievalAblationGroup.D_AST_RRF, repo, question);
        assertThat(degradedD.failed()).isFalse();
        assertThat(degradedD.degraded()).isTrue();
        assertThat(degradedD.vectorFailed()).isTrue();
        assertThat(degradedD.keywordFailed()).isFalse();
        assertThat(degradedD.finalCandidates()).isNotEmpty();

        // 3. 向量与关键词双路同时失败 -> D/E 均标记 failed=true
        RetrievalAblationRunner bothFailingRunner = new RetrievalAblationRunner(
                (s, r, c, q, k, l) -> {
                    throw new IllegalStateException("vector down");
                },
                (r, c, q, k, l) -> {
                    throw new IllegalStateException("keyword down");
                },
                new RetrievalAblationPorts.OfflineRerankFixture(),
                RetrievalAblationRunner.AblationHyperParams.standard()
        );
        RetrievalAblationRunner.QueryGroupRun failedE =
                bothFailingRunner.executeSingle(RetrievalAblationGroup.E_AST_RRF_RERANK, repo, question);
        assertThat(failedE.failed()).isTrue();
        assertThat(failedE.vectorFailed()).isTrue();
        assertThat(failedE.keywordFailed()).isTrue();
        assertThat(failedE.finalCandidates()).isEmpty();

        // 4. 端口返回越界 Commit 候选 -> Runner 防御性二次拦截并计数
        RetrievalAblationRunner leakyPortRunner = new RetrievalAblationRunner(
                (s, r, c, q, k, l) -> List.of(
                        RetrievedCodeCandidate.builder()
                                .pointId("leak-v2")
                                .repoId(repo.repoId())
                                .commitSha(COMMIT_V2) // 错误版本
                                .filePath("src/main/java/demo/PoolManager.java")
                                .language("java")
                                .symbolType("METHOD")
                                .symbolName("borrowConnection")
                                .startLine(1)
                                .endLine(30)
                                .content("leaked")
                                .vectorScore(0.99d)
                                .vectorRank(1)
                                .build()
                ),
                new RetrievalAblationPorts.RealKeywordSearchAdapter(fixture.keywordRetriever()),
                new RetrievalAblationPorts.OfflineRerankFixture(),
                RetrievalAblationRunner.AblationHyperParams.standard()
        );
        RetrievalAblationRunner.QueryGroupRun isolatedRun =
                leakyPortRunner.executeSingle(RetrievalAblationGroup.B_AST_VECTOR, repo, question);
        assertThat(isolatedRun.crossScopeFilteredCount()).isEqualTo(1);
        assertThat(isolatedRun.vectorCandidates()).isEmpty();
        assertThat(isolatedRun.finalCandidates()).isEmpty();
    }

    private OfflineMiniFixture buildMiniFixture() {
        String poolManagerSource = """
                package demo;

                public class PoolManager {
                    private final LeakDetector leakDetector;

                    public PoolManager(LeakDetector leakDetector) {
                        this.leakDetector = leakDetector;
                    }

                    public String borrowConnection(long timeoutMs) {
                        if (timeoutMs <= 0) {
                            throw new IllegalArgumentException("timeoutMs must be positive");
                        }
                        leakDetector.scheduleCheck("conn-1");
                        return "conn-1";
                    }
                }
                """;
        String leakDetectorSource = """
                package demo;

                public class LeakDetector {
                    public void scheduleCheck(String connId) {
                        if (connId == null || connId.isBlank()) {
                            throw new IllegalArgumentException("connId blank");
                        }
                        recordLease(connId);
                    }

                    private void recordLease(String connId) {
                        // track active lease
                    }
                }
                """;

        Long alphaId = 2001L;
        Long betaId = 2002L;

        RetrievalAblationPorts.OfflineVectorFixture vectorFixture = new RetrievalAblationPorts.OfflineVectorFixture();
        RetrievalAblationPorts.InMemoryKeywordSymbolStore keywordStore =
                new RetrievalAblationPorts.InMemoryKeywordSymbolStore(objectMapper);

        indexSource(alphaId, COMMIT_V1, "src/main/java/demo/PoolManager.java", poolManagerSource, vectorFixture, keywordStore);
        indexSource(alphaId, COMMIT_V1, "src/main/java/demo/LeakDetector.java", leakDetectorSource, vectorFixture, keywordStore);
        // 写入同一仓库旧版本 COMMIT_V2 用于验证隔离不串味
        indexSource(alphaId, COMMIT_V2, "src/main/java/demo/PoolManager.java", poolManagerSource, vectorFixture, keywordStore);
        // 写入第二个仓库用于独立选择测试
        indexSource(betaId, COMMIT_V1, "src/main/java/demo/LeakDetector.java", leakDetectorSource, vectorFixture, keywordStore);

        RetrievalEvalDataset.DatasetDocument dataset = new RetrievalEvalDataset.DatasetDocument(
                "fixture-1.0",
                "离线最小可运行验收数据集",
                List.of(
                        new RetrievalEvalDataset.RepoTarget("demo/alpha", "work/eval/none-alpha", alphaId, COMMIT_V1),
                        new RetrievalEvalDataset.RepoTarget("demo/beta", "work/eval/none-beta", betaId, COMMIT_V1)
                ),
                List.of(
                        new RetrievalEvalDataset.EvalQuestion(
                                "DEMO-01", "demo/alpha", COMMIT_V1,
                                RetrievalEvalDataset.QuestionCategory.EXACT_SYMBOL,
                                "PoolManager.borrowConnection 如何校验 timeoutMs 并调度 leakDetector？",
                                List.of(new RetrievalEvalDataset.EvidenceSpec(
                                        "E1", "src/main/java/demo/PoolManager.java", 10, 16, "borrowConnection", true, "scheduleCheck"))
                        ),
                        new RetrievalEvalDataset.EvalQuestion(
                                "DEMO-02", "demo/alpha", COMMIT_V1,
                                RetrievalEvalDataset.QuestionCategory.CROSS_FILE,
                                "borrowConnection 如何跨文件调用 LeakDetector.scheduleCheck？",
                                List.of(
                                        new RetrievalEvalDataset.EvidenceSpec(
                                                "E1", "src/main/java/demo/PoolManager.java", 10, 16, "borrowConnection", true, "scheduleCheck"),
                                        new RetrievalEvalDataset.EvidenceSpec(
                                                "E2", "src/main/java/demo/LeakDetector.java", 4, 9, "scheduleCheck", true, "recordLease")
                                )
                        ),
                        new RetrievalEvalDataset.EvalQuestion(
                                "DEMO-03", "demo/beta", COMMIT_V1,
                                RetrievalEvalDataset.QuestionCategory.EXCEPTION_BOUNDARY,
                                "LeakDetector.scheduleCheck 遇到空 connId 如何抛 IllegalArgumentException？",
                                List.of(new RetrievalEvalDataset.EvidenceSpec(
                                        "E1", "src/main/java/demo/LeakDetector.java", 4, 9, "scheduleCheck", true, "IllegalArgumentException"))
                        )
                )
        );
        return new OfflineMiniFixture(dataset, vectorFixture, keywordStore.createKeywordSymbolRetriever());
    }

    private void indexSource(Long repoId,
                             String commitSha,
                             String filePath,
                             String source,
                             RetrievalAblationPorts.OfflineVectorFixture vectorFixture,
                             RetrievalAblationPorts.InMemoryKeywordSymbolStore keywordStore) {
        List<ParsedCodeChunk> genericChunks = genericCodeSplitter.split(filePath, "java", source);
        List<ParsedCodeChunk> astChunks = javaAstCodeParser.parse(filePath, source).orElse(genericChunks);
        vectorFixture.indexChunks(RetrievalAblationGroup.ChunkingStrategy.GENERIC_LINE_80_15, repoId, commitSha, genericChunks);
        vectorFixture.indexChunks(RetrievalAblationGroup.ChunkingStrategy.JAVA_AST, repoId, commitSha, astChunks);
        keywordStore.indexChunks(repoId, commitSha, astChunks);
    }

    private record OfflineMiniFixture(
            RetrievalEvalDataset.DatasetDocument dataset,
            RetrievalAblationPorts.OfflineVectorFixture vectorFixture,
            KeywordSymbolRetriever keywordRetriever
    ) {
    }
}

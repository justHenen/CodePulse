package com.codepulse.service.eval.retrieval;

import com.codepulse.service.retrieval.RetrievedCodeCandidate;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 1B 检索消融指标计算、核心区间命中口径、跨版本隔离、按证据去重宏 Recall@5 与失败计分单元测试。
 */
class RetrievalEvalMetricsTest {

    private static final Long REPO_ID = 1001L;
    private static final String COMMIT_A = "afbb9ddb9ddbf39598e3e03af4cb868c4471d063";
    private static final String COMMIT_B = "1111111111111111111111111111111111111111";

    @Test
    void shouldRejectSingleLineEdgeOverlapAndEnforceCoreSpanCoverageThreshold() {
        // 10 行核心行为证据（L20-L29），要求至少覆盖 max(2, ceil(10 * 0.5)) = 5 行
        RetrievalEvalDataset.EvidenceSpec ev10 = new RetrievalEvalDataset.EvidenceSpec(
                "E1", "src/main/java/demo/Pool.java", 20, 29, "borrow", true, "borrow(");

        // 仅擦到方法声明或边缘 1 行（L10-L20，仅重叠第 20 行）-> 不得算命中
        RetrievedCodeCandidate edgeTouch1Line = candidate(REPO_ID, COMMIT_A, "src/main/java/demo/Pool.java", 10, 20);
        assertThat(RetrievalEvalMetrics.isEvidenceMatched(REPO_ID, COMMIT_A, ev10, edgeTouch1Line)).isFalse();

        // 覆盖 4 行（L20-L23，40% < 50%）-> 不得算命中
        RetrievedCodeCandidate partial4Lines = candidate(REPO_ID, COMMIT_A, "src/main/java/demo/Pool.java", 1, 23);
        assertThat(RetrievalEvalMetrics.isEvidenceMatched(REPO_ID, COMMIT_A, ev10, partial4Lines)).isFalse();

        // 覆盖 5 行（L20-L24，50% >= 50%）-> 命中（无需窗口覆盖整段超长方法）
        RetrievedCodeCandidate windowHalfCover = candidate(REPO_ID, COMMIT_A, "src/main/java/demo/Pool.java", 1, 24);
        assertThat(RetrievalEvalMetrics.isEvidenceMatched(REPO_ID, COMMIT_A, ev10, windowHalfCover)).isTrue();

        // 3 行短核心证据（如 L65-L67）：要求 max(2, ceil(3 * 0.5)) = 2 行，擦 1 行不得命中，覆 2 行命中
        RetrievalEvalDataset.EvidenceSpec ev3 = new RetrievalEvalDataset.EvidenceSpec(
                "E2", "src/main/java/demo/Filter.java", 65, 67, "excludeField", true, "excludeField(");
        assertThat(RetrievalEvalMetrics.isEvidenceMatched(REPO_ID, COMMIT_A, ev3,
                candidate(REPO_ID, COMMIT_A, "src/main/java/demo/Filter.java", 50, 65))).isFalse();
        assertThat(RetrievalEvalMetrics.isEvidenceMatched(REPO_ID, COMMIT_A, ev3,
                candidate(REPO_ID, COMMIT_A, "src/main/java/demo/Filter.java", 50, 66))).isTrue();
    }

    @Test
    void shouldStrictlyEnforceCrossVersionAndCrossRepoIsolation() {
        RetrievalEvalDataset.EvidenceSpec ev = new RetrievalEvalDataset.EvidenceSpec(
                "E1", "src/main/java/demo/Pool.java", 20, 29, "borrow", true, "borrow(");

        // 路径与行号完全一致，但 commitSha 不同 -> 绝对不能算命中
        RetrievedCodeCandidate wrongCommit = candidate(REPO_ID, COMMIT_B, "src/main/java/demo/Pool.java", 15, 40);
        assertThat(RetrievalEvalMetrics.isEvidenceMatched(REPO_ID, COMMIT_A, ev, wrongCommit)).isFalse();

        // 路径与行号完全一致，但 repoId 不同 -> 绝对不能算命中
        RetrievedCodeCandidate wrongRepo = candidate(9999L, COMMIT_A, "src/main/java/demo/Pool.java", 15, 40);
        assertThat(RetrievalEvalMetrics.isEvidenceMatched(REPO_ID, COMMIT_A, ev, wrongRepo)).isFalse();

        // 文件路径不同 -> 不命中
        RetrievedCodeCandidate wrongFile = candidate(REPO_ID, COMMIT_A, "src/main/java/demo/Other.java", 15, 40);
        assertThat(RetrievalEvalMetrics.isEvidenceMatched(REPO_ID, COMMIT_A, ev, wrongFile)).isFalse();
    }

    @Test
    void shouldDeduplicateRepeatedChunksHittingSameEvidenceInMacroRecallAt5() {
        RetrievalEvalDataset.EvalQuestion crossFileQuestion = new RetrievalEvalDataset.EvalQuestion(
                "Q-CROSS-1",
                "demo/repo",
                COMMIT_A,
                RetrievalEvalDataset.QuestionCategory.CROSS_FILE,
                "跨文件协同流程",
                List.of(
                        new RetrievalEvalDataset.EvidenceSpec("E1", "src/main/java/demo/A.java", 10, 20, "foo", true, "foo"),
                        new RetrievalEvalDataset.EvidenceSpec("E2", "src/main/java/demo/B.java", 30, 40, "bar", true, "bar")
                )
        );

        // Top-5 里有 3 个不同重叠切片全部命中 E1，但 0 个命中 E2：按证据去重后 Recall@5 必须为 1/2 = 0.50（绝非 3/2 或 1.0）
        List<RetrievedCodeCandidate> top5 = List.of(
                candidate(REPO_ID, COMMIT_A, "src/main/java/demo/Noise.java", 1, 50),
                candidate(REPO_ID, COMMIT_A, "src/main/java/demo/A.java", 1, 25),
                candidate(REPO_ID, COMMIT_A, "src/main/java/demo/A.java", 10, 30),
                candidate(REPO_ID, COMMIT_A, "src/main/java/demo/A.java", 8, 22),
                candidate(REPO_ID, COMMIT_A, "src/main/java/demo/B.java", 1, 30) // 仅擦到 B.java 1 行，不得命中 E2
        );

        RetrievalAblationRunner.QueryGroupRun run = makeRun(
                RetrievalAblationGroup.D_AST_RRF, crossFileQuestion, top5, 42L, false, false);
        RetrievalEvalMetrics.QueryMetrics qm = RetrievalEvalMetrics.evaluateQuery(crossFileQuestion, run);

        assertThat(qm.hitAt5()).isTrue();
        assertThat(qm.matchedRequiredCount()).isEqualTo(1);
        assertThat(qm.totalRequiredCount()).isEqualTo(2);
        assertThat(qm.matchedEvidenceIds()).containsExactly("E1");
        assertThat(qm.recallAt5()).isCloseTo(0.50d, within(1e-6));
        // 首次有效命中在第 2 位 -> MRR@5 = 0.5
        assertThat(qm.firstHitRank()).isEqualTo(2);
        assertThat(qm.mrrAt5()).isCloseTo(0.50d, within(1e-6));
    }

    @Test
    void shouldIncludeFailedQueriesInDenominatorAndComputeCategoryAndPercentilesCorrectly() {
        RetrievalEvalDataset.EvalQuestion q1 = new RetrievalEvalDataset.EvalQuestion(
                "Q-1", "demo/repo1", COMMIT_A, RetrievalEvalDataset.QuestionCategory.EXACT_SYMBOL, "问题一",
                List.of(new RetrievalEvalDataset.EvidenceSpec("E1", "src/main/java/demo/A.java", 10, 19, "a", true, "a"))
        );
        RetrievalEvalDataset.EvalQuestion q2 = new RetrievalEvalDataset.EvalQuestion(
                "Q-2", "demo/repo1", COMMIT_A, RetrievalEvalDataset.QuestionCategory.EXACT_SYMBOL, "问题二",
                List.of(new RetrievalEvalDataset.EvidenceSpec("E1", "src/main/java/demo/B.java", 10, 19, "b", true, "b"))
        );
        RetrievalEvalDataset.EvalQuestion q3 = new RetrievalEvalDataset.EvalQuestion(
                "Q-3", "demo/repo2", COMMIT_A, RetrievalEvalDataset.QuestionCategory.EXCEPTION_BOUNDARY, "问题三",
                List.of(
                        new RetrievalEvalDataset.EvidenceSpec("E1", "src/main/java/demo/C.java", 10, 19, "c", true, "c"),
                        new RetrievalEvalDataset.EvidenceSpec("E2", "src/main/java/demo/D.java", 10, 19, "d", true, "d")
                )
        );
        RetrievalEvalDataset.EvalQuestion q4 = new RetrievalEvalDataset.EvalQuestion(
                "Q-4", "demo/repo2", COMMIT_A, RetrievalEvalDataset.QuestionCategory.EXCEPTION_BOUNDARY, "问题四",
                List.of(new RetrievalEvalDataset.EvidenceSpec("E1", "src/main/java/demo/E.java", 10, 19, "e", true, "e"))
        );

        // q1: 第 1 位命中 -> hit=1, recall=1.0, mrr=1.0, 10ms
        var r1 = makeRun(RetrievalAblationGroup.E_AST_RRF_RERANK, q1,
                List.of(candidate(REPO_ID, COMMIT_A, "src/main/java/demo/A.java", 10, 20)), 10L, false, false);
        // q2: 致命失败 -> 即使强塞候选也必须计 0 且计入分母, 20ms
        var r2 = makeRun(RetrievalAblationGroup.E_AST_RRF_RERANK, q2,
                List.of(candidate(REPO_ID, COMMIT_A, "src/main/java/demo/B.java", 10, 20)), 20L, true, false);
        // q3: 降级成功，第 4 位命中 E1（未命中 E2）-> hit=1, recall=0.5, mrr=0.25, 30ms
        var r3 = makeRun(RetrievalAblationGroup.E_AST_RRF_RERANK, q3,
                List.of(
                        candidate(REPO_ID, COMMIT_A, "src/main/java/demo/X.java", 1, 10),
                        candidate(REPO_ID, COMMIT_A, "src/main/java/demo/Y.java", 1, 10),
                        candidate(REPO_ID, COMMIT_A, "src/main/java/demo/Z.java", 1, 10),
                        candidate(REPO_ID, COMMIT_A, "src/main/java/demo/C.java", 10, 19)
                ), 30L, false, true);
        // q4: 第 6 位才出现目标 -> 超出 Top-5 -> hit=0, recall=0.0, mrr=0.0, 100ms
        var r4 = makeRun(RetrievalAblationGroup.E_AST_RRF_RERANK, q4,
                List.of(
                        candidate(REPO_ID, COMMIT_A, "src/main/java/demo/N1.java", 1, 10),
                        candidate(REPO_ID, COMMIT_A, "src/main/java/demo/N2.java", 1, 10),
                        candidate(REPO_ID, COMMIT_A, "src/main/java/demo/N3.java", 1, 10),
                        candidate(REPO_ID, COMMIT_A, "src/main/java/demo/N4.java", 1, 10),
                        candidate(REPO_ID, COMMIT_A, "src/main/java/demo/N5.java", 1, 10),
                        candidate(REPO_ID, COMMIT_A, "src/main/java/demo/E.java", 10, 19)
                ), 100L, false, false);

        RetrievalAblationRunner.AblationExecutionResult exec = new RetrievalAblationRunner.AblationExecutionResult(
                RetrievalAblationRunner.AblationHyperParams.standard(),
                List.of(q1, q2, q3, q4),
                List.of(RetrievalAblationGroup.E_AST_RRF_RERANK),
                Map.of(RetrievalAblationGroup.E_AST_RRF_RERANK, List.of(r1, r2, r3, r4))
        );

        Map<RetrievalAblationGroup, RetrievalEvalMetrics.GroupMetricsReport> reports = RetrievalEvalMetrics.evaluateAll(exec);
        RetrievalEvalMetrics.GroupMetricsReport report = reports.get(RetrievalAblationGroup.E_AST_RRF_RERANK);
        assertThat(report).isNotNull();

        // 总体分母为 4（含失败样本 q2）：Hit@5 = 2/4 = 0.50, MacroRecall@5 = (1.0+0+0.5+0)/4 = 0.375, MRR@5 = (1.0+0+0.25+0)/4 = 0.3125
        RetrievalEvalMetrics.SliceMetrics overall = report.overall();
        assertThat(overall.totalQueries()).isEqualTo(4);
        assertThat(overall.failedQueries()).isEqualTo(1);
        assertThat(overall.degradedQueries()).isEqualTo(1);
        assertThat(overall.hitAt5()).isCloseTo(0.50d, within(1e-4));
        assertThat(overall.macroRecallAt5()).isCloseTo(0.375d, within(1e-4));
        assertThat(overall.mrrAt5()).isCloseTo(0.3125d, within(1e-4));
        // 延迟 [10, 20, 30, 100]: P50 = 20, P95 = 100
        assertThat(overall.p50LatencyMs()).isEqualTo(20L);
        assertThat(overall.p95LatencyMs()).isEqualTo(100L);

        // 按题型分类：EXACT_SYMBOL (q1, q2) 含 1 次失败，Hit@5 = 0.5, Recall = 0.5
        RetrievalEvalMetrics.SliceMetrics exactSlice = report.byCategory().get(RetrievalEvalDataset.QuestionCategory.EXACT_SYMBOL);
        assertThat(exactSlice.totalQueries()).isEqualTo(2);
        assertThat(exactSlice.failedQueries()).isEqualTo(1);
        assertThat(exactSlice.hitAt5()).isCloseTo(0.50d, within(1e-4));

        // 按仓库统计
        assertThat(report.byRepo().keySet()).containsExactly("demo/repo1", "demo/repo2");
        assertThat(report.byRepo().get("demo/repo2").macroRecallAt5()).isCloseTo(0.25d, within(1e-4));
    }

    private RetrievedCodeCandidate candidate(Long repoId, String commitSha, String filePath, int startLine, int endLine) {
        return RetrievedCodeCandidate.builder()
                .pointId(repoId + ":" + commitSha + ":" + filePath + ":" + startLine + "-" + endLine)
                .repoId(repoId)
                .commitSha(commitSha)
                .filePath(filePath)
                .language("java")
                .symbolType("METHOD")
                .symbolName("sym")
                .startLine(startLine)
                .endLine(endLine)
                .content("code")
                .build();
    }

    private RetrievalAblationRunner.QueryGroupRun makeRun(RetrievalAblationGroup group,
                                                          RetrievalEvalDataset.EvalQuestion question,
                                                          List<RetrievedCodeCandidate> finalCandidates,
                                                          long totalMs,
                                                          boolean failed,
                                                          boolean degraded) {
        return new RetrievalAblationRunner.QueryGroupRun(
                group,
                question.id(),
                question.repoKey(),
                REPO_ID,
                question.commitSha(),
                question.category(),
                question.question(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                finalCandidates,
                new RetrievalAblationRunner.StageTimingsMs(0L, 0L, 0L, 0L, totalMs),
                failed,
                degraded,
                false,
                false,
                degraded,
                failed ? "simulated error" : "",
                0
        );
    }
}

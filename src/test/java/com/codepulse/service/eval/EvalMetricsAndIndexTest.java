package com.codepulse.service.eval;

import com.codepulse.dto.PrReviewFindingVO;
import com.codepulse.entity.CodeSymbol;
import com.codepulse.entity.RepoProject;
import com.codepulse.mapper.CodeSymbolMapper;
import com.codepulse.service.parser.JavaAstCodeParser;
import com.codepulse.service.parser.ParsedCodeChunk;
import com.codepulse.service.review.PrReviewEngine;
import com.codepulse.service.review.PrReviewToolExecutor;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 评测指标计算逻辑与内存符号查询语义一致性离线单元测试（不联网、不调模型）。
 */
class EvalMetricsAndIndexTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void shouldMatchLocationWithThreeLineToleranceAndStrictFilePath() {
        EvalDatasetLoader.ExpectedLocation expected =
                new EvalDatasetLoader.ExpectedLocation("src/main/java/com/demo/Service.java", 100, 105);

        // 精确命中
        assertThat(EvalMetricsCalculator.matchesLocation(
                finding("P1", "src/main/java/com/demo/Service.java", 101, 103), expected)).isTrue();
        // 前向容差边界：100 - 3 = 97 命中，96 不命中
        assertThat(EvalMetricsCalculator.matchesLocation(
                finding("P1", "src/main/java/com/demo/Service.java", 97, 97), expected)).isTrue();
        assertThat(EvalMetricsCalculator.matchesLocation(
                finding("P1", "src/main/java/com/demo/Service.java", 96, 96), expected)).isFalse();
        // 后向容差边界：105 + 3 = 108 命中，109 不命中
        assertThat(EvalMetricsCalculator.matchesLocation(
                finding("P1", "src/main/java/com/demo/Service.java", 108, 112), expected)).isTrue();
        assertThat(EvalMetricsCalculator.matchesLocation(
                finding("P1", "src/main/java/com/demo/Service.java", 109, 112), expected)).isFalse();
        // 文件路径不同不命中
        assertThat(EvalMetricsCalculator.matchesLocation(
                finding("P1", "src/main/java/com/demo/Other.java", 100, 105), expected)).isFalse();
    }

    @Test
    void shouldComputeRecallCrossFileFalsePositiveFailureInDenominatorAndMultiRunMean() {
        EvalDatasetLoader.EvalCase crossDefectHit = sampleCase("DEF-A", EvalDatasetLoader.CaseType.DEFECT, true,
                List.of(new EvalDatasetLoader.ExpectedLocation("src/A.java", 20, 22)));
        EvalDatasetLoader.EvalCase crossDefectFailed = sampleCase("DEF-B", EvalDatasetLoader.CaseType.DEFECT, true,
                List.of(new EvalDatasetLoader.ExpectedLocation("src/B.java", 30, 35)));
        EvalDatasetLoader.EvalCase localDefectMiss = sampleCase("DEF-C", EvalDatasetLoader.CaseType.DEFECT, false,
                List.of(new EvalDatasetLoader.ExpectedLocation("src/C.java", 40, 42)));
        EvalDatasetLoader.EvalCase cleanP2Pass = sampleCase("CLN-A", EvalDatasetLoader.CaseType.CLEAN, false, List.of());
        EvalDatasetLoader.EvalCase cleanP1Fp = sampleCase("CLN-B", EvalDatasetLoader.CaseType.CLEAN, false, List.of());

        // 第 1 轮：DEF-A 命中（容差内），DEF-B 抛异常（计失败且保留分母），DEF-C 未命中，CLN-A 仅 P2（不算误报），CLN-B 报 P1（算误报）
        List<EvalMetricsCalculator.CaseOutcome> run1Outcomes = List.of(
                EvalMetricsCalculator.evaluateSuccess(crossDefectHit,
                        new PrReviewEngine.ReviewEngineResult("ok", "MEDIUM",
                                List.of(finding("P1", "src/A.java", 25, 25)), 0, 1, 0, 2,
                                List.of("lookup_method_callees(foo)")), 1000L),
                EvalMetricsCalculator.evaluateFailure(crossDefectFailed, 500L,
                        List.of("lookup_method_callers(bar)"), new IllegalStateException("模型输出 JSON 解析失败")),
                EvalMetricsCalculator.evaluateSuccess(localDefectMiss,
                        new PrReviewEngine.ReviewEngineResult("ok", "LOW",
                                List.of(finding("P2", "src/C.java", 10, 12)), 0, 0, 1, 1, List.of()), 800L),
                EvalMetricsCalculator.evaluateSuccess(cleanP2Pass,
                        new PrReviewEngine.ReviewEngineResult("ok", "LOW",
                                List.of(finding("P2", "src/Clean1.java", 5, 5)), 0, 0, 1, 1, List.of()), 600L),
                EvalMetricsCalculator.evaluateSuccess(cleanP1Fp,
                        new PrReviewEngine.ReviewEngineResult("ok", "MEDIUM",
                                List.of(finding("P1", "src/Clean2.java", 8, 9)), 0, 1, 0, 2,
                                List.of("read_code_lines(Clean2.java)")), 1100L)
        );
        EvalMetricsCalculator.RunSummary run1 =
                EvalMetricsCalculator.summarizeRun(EvalMetricsCalculator.EvalMode.AGENT, 1, run1Outcomes);

        // 验证失败样本留在分母中：defectCases=3（非 2），crossFileDefectCases=2（非 1）
        assertThat(run1.totalCases()).isEqualTo(5);
        assertThat(run1.failedCases()).isEqualTo(1);
        assertThat(run1.defectCases()).isEqualTo(3);
        assertThat(run1.defectHits()).isEqualTo(1);
        assertThat(run1.defectRecall()).isCloseTo(1.0 / 3.0, within(1e-6));
        assertThat(run1.crossFileDefectCases()).isEqualTo(2);
        assertThat(run1.crossFileHits()).isEqualTo(1);
        assertThat(run1.crossFileRecall()).isCloseTo(0.5, within(1e-6));
        assertThat(run1.cleanCases()).isEqualTo(2);
        assertThat(run1.cleanFalsePositives()).isEqualTo(1);
        assertThat(run1.falsePositiveRate()).isCloseTo(0.5, within(1e-6));
        assertThat(run1.avgFindingsPerPr()).isCloseTo(4.0 / 5.0, within(1e-6));
        assertThat(run1.avgLatencyMs()).isCloseTo(800.0, within(1e-6));
        assertThat(run1.avgToolCalls()).isCloseTo(3.0 / 5.0, within(1e-6));

        // 第 2 轮：全部 3 个缺陷命中、0 误报、0 失败
        List<EvalMetricsCalculator.CaseOutcome> run2Outcomes = List.of(
                EvalMetricsCalculator.evaluateSuccess(crossDefectHit,
                        new PrReviewEngine.ReviewEngineResult("ok", "HIGH",
                                List.of(finding("P0", "src/A.java", 20, 22)), 1, 0, 0, 2, List.of("t1")), 1200L),
                EvalMetricsCalculator.evaluateSuccess(crossDefectFailed,
                        new PrReviewEngine.ReviewEngineResult("ok", "MEDIUM",
                                List.of(finding("P1", "src/B.java", 31, 31)), 0, 1, 0, 2, List.of("t1", "t2")), 1200L),
                EvalMetricsCalculator.evaluateSuccess(localDefectMiss,
                        new PrReviewEngine.ReviewEngineResult("ok", "MEDIUM",
                                List.of(finding("P1", "src/C.java", 40, 41)), 0, 1, 0, 1, List.of()), 600L),
                EvalMetricsCalculator.evaluateSuccess(cleanP2Pass,
                        new PrReviewEngine.ReviewEngineResult("ok", "CLEAN", List.of(), 0, 0, 0, 1, List.of()), 500L),
                EvalMetricsCalculator.evaluateSuccess(cleanP1Fp,
                        new PrReviewEngine.ReviewEngineResult("ok", "CLEAN", List.of(), 0, 0, 0, 1, List.of()), 500L)
        );
        EvalMetricsCalculator.RunSummary run2 =
                EvalMetricsCalculator.summarizeRun(EvalMetricsCalculator.EvalMode.AGENT, 2, run2Outcomes);

        assertThat(run2.defectRecall()).isCloseTo(1.0, within(1e-6));
        assertThat(run2.crossFileRecall()).isCloseTo(1.0, within(1e-6));
        assertThat(run2.falsePositiveRate()).isCloseTo(0.0, within(1e-6));

        EvalMetricsCalculator.AggregatedModeReport agg =
                EvalMetricsCalculator.aggregateRuns(EvalMetricsCalculator.EvalMode.AGENT, List.of(run1, run2));
        assertThat(agg.runCount()).isEqualTo(2);
        assertThat(agg.meanDefectRecall()).isCloseTo(((1.0 / 3.0) + 1.0) / 2.0, within(1e-6));
        assertThat(agg.meanCrossFileRecall()).isCloseTo(0.75, within(1e-6));
        assertThat(agg.meanFalsePositiveRate()).isCloseTo(0.25, within(1e-6));
        assertThat(agg.totalFailures()).isEqualTo(1);
        assertThat(agg.meanFailuresPerRun()).isCloseTo(0.5, within(1e-6));

        // 确认 Markdown 渲染包含「位置命中」与「人工确认」区分说明
        String md = EvalReportWriter.renderMarkdown(new EvalReportWriter.FullEvalReport(
                "2026-12-27T10:00:00", "mock-model", 2, 5, agg, agg));
        assertThat(md).contains("位置命中").contains("人工确认");
    }

    @Test
    void shouldMatchProductionCodeSymbolMapperSqlRulesAndExecuteToolsInMemory() {
        InMemoryRepoIndex index = new InMemoryRepoIndex();
        Long repoId = 42L;
        String commitA = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        String commitB = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

        index.registerRepo(RepoProject.builder()
                .id(repoId)
                .repoKey("demo/repo")
                .activeCommitSha(commitA)
                .status("READY")
                .build());

        // 写入同一 repo 的 3 条 caller 记录 + 1 条其他 commit 记录 + 1 条空 calledSymbols 记录
        index.addSymbol(CodeSymbol.builder()
                .id(10L).pointId("p-10").repoId(repoId).commitSha(commitA)
                .filePath("src/main/java/com/demo/BController.java").language("java").symbolType("METHOD")
                .symbolName("handleUpdate").qualifiedName("com.demo.BController#handleUpdate()")
                .calledSymbols("[\"owner.addPet\",\"owners.save\"]")
                .startLine(20).endLine(25).content("owner.addPet(pet);").build());
        index.addSymbol(CodeSymbol.builder()
                .id(5L).pointId("p-5").repoId(repoId).commitSha(commitA)
                .filePath("src/main/java/com/demo/AController.java").language("java").symbolType("METHOD")
                .symbolName("createPet").qualifiedName("com.demo.AController#createPet()")
                .calledSymbols("[\"addPetHelper\"]")
                .startLine(10).endLine(15).content("addPetHelper(pet);").build());
        index.addSymbol(CodeSymbol.builder()
                .id(20L).pointId("p-20").repoId(repoId).commitSha(commitA)
                .filePath("src/main/java/com/demo/CController.java").language("java").symbolType("METHOD")
                .symbolName("thirdCaller").qualifiedName("com.demo.CController#thirdCaller()")
                .calledSymbols("[\"addPet\"]")
                .startLine(30).endLine(35).content("addPet(pet);").build());
        index.addSymbol(CodeSymbol.builder()
                .id(1L).pointId("p-other-commit").repoId(repoId).commitSha(commitB)
                .filePath("src/main/java/com/demo/OtherVersion.java").language("java").symbolType("METHOD")
                .symbolName("oldCaller").qualifiedName("com.demo.OtherVersion#oldCaller()")
                .calledSymbols("[\"addPet\"]")
                .startLine(1).endLine(5).content("addPet(pet);").build());
        index.addSymbol(CodeSymbol.builder()
                .id(3L).pointId("p-empty-calls").repoId(repoId).commitSha(commitA)
                .filePath("src/main/java/com/demo/Owner.java").language("java").symbolType("METHOD")
                .symbolName("addPet").qualifiedName("com.demo.Owner#addPet(Pet)")
                .calledSymbols("[]")
                .startLine(1).endLine(5)
                .content("public void addPet(Pet pet) {\n  if (pet.isNew()) {\n    pets.add(pet);\n  }\n}").build());
        index.addSymbol(CodeSymbol.builder()
                .id(4L).pointId("p-cfg").repoId(repoId).commitSha(commitA)
                .filePath("src/main/java/com/demo/SecurityConfig.java").language("java").symbolType("CLASS")
                .symbolName("SecurityConfig").qualifiedName("com.demo.SecurityConfig")
                .annotations("[\"@Configuration\"]").calledSymbols("[]")
                .startLine(1).endLine(4).content("@Configuration\npublic class SecurityConfig {}").build());

        CodeSymbolMapper mapper = index.asCodeSymbolMapper();

        // 1. selectCallerSymbols：LIKE 子串匹配（含大小写不敏感、匹配 addPetHelper 与 owner.addPet）、排除不同 commit 与 []、按 id ASC 排序且遵守 limit
        List<CodeSymbol> callers = mapper.selectCallerSymbols(repoId, commitA, List.of("ADDPET"), 2);
        assertThat(callers).extracting(CodeSymbol::getId).containsExactly(5L, 10L);

        // 2. selectCalleeSymbols：精确 symbol_name IN 匹配（不匹配 addPetHelper）、遵守 repoId + commitSha 隔离
        List<CodeSymbol> callees = mapper.selectCalleeSymbols(repoId, commitA, List.of("addPet"), 5);
        assertThat(callees).extracting(CodeSymbol::getSymbolName).containsExactly("addPet");

        // 3. selectRelatedConfigSymbols：命中 filePath LIKE '%Config%' / annotations LIKE '%Configuration%'
        List<CodeSymbol> configs = mapper.selectRelatedConfigSymbols(repoId, commitA, 5);
        assertThat(configs).extracting(CodeSymbol::getSymbolName).containsExactly("SecurityConfig");

        // 4. 端到端通过真实 PrReviewToolExecutor + SourceSnippetService 执行 4 类工具调用
        PrReviewToolExecutor executor = index.createToolExecutor(objectMapper);
        PrReviewToolExecutor.AgentToolSession session = executor.openRepositorySession(repoId, commitA, List.of());

        String calleeOut = executor.execute(ToolExecutionRequest.builder()
                .id("call-1")
                .name(PrReviewToolExecutor.TOOL_LOOKUP_CALLEES)
                .arguments("{\"symbolName\":\"owner.addPet\"}")
                .build(), session);
        assertThat(calleeOut).contains("if (pet.isNew())");

        String readOut = executor.execute(ToolExecutionRequest.builder()
                .id("call-2")
                .name(PrReviewToolExecutor.TOOL_READ_CODE_LINES)
                .arguments("{\"filePath\":\"src/main/java/com/demo/Owner.java\",\"startLine\":1,\"endLine\":5}")
                .build(), session);
        assertThat(readOut).contains("L1: public void addPet(Pet pet) {");
        assertThat(session.getToolTrace()).hasSize(2);

        // 5. 顺带验证真实 JavaAstCodeParser 能为内存索引正确提取 calledSymbols
        JavaAstCodeParser parser = new JavaAstCodeParser();
        List<ParsedCodeChunk> chunks = parser.parse("src/main/java/Demo.java", """
                package com.demo;
                public class Demo {
                    public void run() { helper.doWork(); }
                }
                """).orElseThrow();
        assertThat(chunks).anySatisfy(c -> {
            assertThat(c.symbolName()).isEqualTo("run");
            assertThat(c.calledSymbols()).contains("helper.doWork");
        });
    }

    private PrReviewFindingVO finding(String severity, String filePath, int startLine, int endLine) {
        return PrReviewFindingVO.builder()
                .severity(severity)
                .dimension("CODE_QUALITY")
                .title("测试告警")
                .filePath(filePath)
                .startLine(startLine)
                .endLine(endLine)
                .evidence("测试证据")
                .suggestion("测试建议")
                .build();
    }

    private EvalDatasetLoader.EvalCase sampleCase(String id,
                                                  EvalDatasetLoader.CaseType type,
                                                  boolean crossFile,
                                                  List<EvalDatasetLoader.ExpectedLocation> locations) {
        return new EvalDatasetLoader.EvalCase(
                id, "demo/repo", "Apache-2.0",
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                type == EvalDatasetLoader.CaseType.DEFECT
                        ? "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
                        : "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                "https://github.com/demo/repo/commit/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                "Neutral title", "Neutral description", "测试根因",
                locations, crossFile, type, false, "patches/DEF-01.patch"
        );
    }
}

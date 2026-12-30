package com.codepulse.service.eval.retrieval;

import com.codepulse.service.parser.GenericCodeSplitter;
import com.codepulse.service.parser.JavaAstCodeParser;
import com.codepulse.service.parser.ParsedCodeChunk;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 1B 正式 60 题 × 五组（300 条）离线模拟适配器全链路联调测试。
 * <p>
 * 复用现有 {@link GitTreeSourceLoader}、{@link GenericCodeSplitter}、{@link JavaAstCodeParser}、
 * {@link RetrievalAblationPorts.OfflineVectorFixture}、{@link RetrievalAblationPorts.InMemoryKeywordSymbolStore}
 * （装配真实 {@code KeywordSymbolRetriever}）、{@link RetrievalAblationPorts.OfflineRerankFixture}、
 * {@link RetrievalAblationRunner}、{@link RetrievalEvalMetrics} 与 {@link RetrievalAblationReportWriter}。
 * <p>
 * 显式开关：{@code -Dcodepulse.retrieval.eval.offlineFullRun=true}；
 * 可选严格筛选属性（非法值或空交集立即抛错，绝不静默通过）：
 * <ul>
 *     <li>{@code -Dcodepulse.retrieval.eval.repos=brettwooldridge/HikariCP,google/gson}</li>
 *     <li>{@code -Dcodepulse.retrieval.eval.questions=HIKARI-01,GSON-01}</li>
 *     <li>{@code -Dcodepulse.retrieval.eval.groups=A,B,C,D,E}</li>
 * </ul>
 * 输出明确标注为离线模拟数据的独立报告到 {@code target/eval-retrieval/offline-full-simulated-latest.{json,md}}，
 * 严禁将其模拟分数当作真实模型成绩引用。
 */
class RetrievalOfflineFullSuiteTest {

    static final String PROP_REPOS = "codepulse.retrieval.eval.repos";
    static final String PROP_QUESTIONS = "codepulse.retrieval.eval.questions";
    static final String PROP_GROUPS = "codepulse.retrieval.eval.groups";

    private static final Path DEFAULT_OUTPUT_DIR = Path.of("target/eval-retrieval");

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final JavaAstCodeParser javaAstCodeParser = new JavaAstCodeParser();
    private final GenericCodeSplitter genericCodeSplitter = new GenericCodeSplitter();

    @Test
    void shouldValidateSelectionFiltersStrictlyWithoutSilentPass() {
        RetrievalEvalDataset.DatasetDocument dataset = RetrievalEvalDataset.load(objectMapper);

        // 1. 留空时默认选中全部 3 仓 60 题 5 组
        RetrievalAblationRunner.RunSelection all = parseAndValidateSelection(dataset, "", "", "");
        assertThat(all.repoKeys()).isEmpty();
        assertThat(all.questionIds()).isEmpty();
        assertThat(all.groups()).hasSize(5);

        // 2. 合法子集筛选
        RetrievalAblationRunner.RunSelection subset = parseAndValidateSelection(
                dataset,
                "brettwooldridge/HikariCP",
                "HIKARI-01,HIKARI-15",
                "A,D,E"
        );
        assertThat(subset.repoKeys()).containsExactly("brettwooldridge/HikariCP");
        assertThat(subset.questionIds()).containsExactly("HIKARI-01", "HIKARI-15");
        assertThat(subset.groups()).containsExactly(
                RetrievalAblationGroup.A_GENERIC_VECTOR,
                RetrievalAblationGroup.D_AST_RRF,
                RetrievalAblationGroup.E_AST_RRF_RERANK
        );

        // 3. 未知仓库 -> 立即抛错，不静默通过
        assertThatThrownBy(() -> parseAndValidateSelection(dataset, "unknown/repo", "", ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未知仓库");

        // 4. 未知题号 -> 立即抛错，不静默通过
        assertThatThrownBy(() -> parseAndValidateSelection(dataset, "", "HIKARI-99", ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未知题目 ID");

        // 5. 未知实验组 -> 立即抛错，不静默通过
        assertThatThrownBy(() -> parseAndValidateSelection(dataset, "", "", "A,Z"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未知的消融实验组");

        // 6. 仓库与题号交集为空 -> 立即抛错，不静默通过
        assertThatThrownBy(() -> parseAndValidateSelection(dataset, "google/gson", "HIKARI-01", "B"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未匹配任何正式评测题目");
    }

    @Test
    @EnabledIfSystemProperty(named = "codepulse.retrieval.eval.offlineFullRun", matches = "true")
    void shouldRunOfficial60QuestionsAcrossFiveGroupsWithOfflineAdaptersAndWriteSimulatedReports() throws Exception {
        RetrievalEvalDataset.DatasetDocument dataset = RetrievalEvalDataset.load(objectMapper);
        RetrievalAblationRunner.RunSelection selection = parseAndValidateSelection(
                dataset,
                System.getProperty(PROP_REPOS, ""),
                System.getProperty(PROP_QUESTIONS, ""),
                System.getProperty(PROP_GROUPS, "")
        );

        List<RetrievalEvalDataset.EvalQuestion> expectedQuestions = dataset.questions().stream()
                .filter(q -> selection.repoKeys().isEmpty() || selection.repoKeys().contains(q.repoKey()))
                .filter(q -> selection.questionIds().isEmpty() || selection.questionIds().contains(q.id()))
                .toList();
        Set<String> neededRepoKeys = expectedQuestions.stream()
                .map(RetrievalEvalDataset.EvalQuestion::repoKey)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        Map<String, RetrievalEvalDataset.RepoTarget> repoMap = RetrievalEvalDataset.indexRepositories(dataset);
        RetrievalAblationPorts.OfflineVectorFixture vectorFixture = new RetrievalAblationPorts.OfflineVectorFixture();
        RetrievalAblationPorts.InMemoryKeywordSymbolStore keywordStore =
                new RetrievalAblationPorts.InMemoryKeywordSymbolStore(objectMapper);

        boolean needsGenericIndex = selection.groups().stream()
                .anyMatch(g -> g.chunkingStrategy() == RetrievalAblationGroup.ChunkingStrategy.GENERIC_LINE_80_15);
        boolean needsAstVectorIndex = selection.groups().stream()
                .anyMatch(g -> g.usesVector() && g.chunkingStrategy() == RetrievalAblationGroup.ChunkingStrategy.JAVA_AST);
        boolean needsAstKeywordIndex = selection.groups().stream()
                .anyMatch(RetrievalAblationGroup::usesKeyword);

        for (String repoKey : neededRepoKeys) {
            RetrievalEvalDataset.RepoTarget repo = repoMap.get(repoKey);
            Path repoDir = Path.of(repo.localDir());
            assertThat(GitTreeSourceLoader.isLocalGitRepoAvailable(repoDir))
                    .as("显式运行离线全量联调时本地仓库必须存在: %s", repoDir.toAbsolutePath())
                    .isTrue();

            List<GitTreeSourceLoader.LoadedSourceFile> files =
                    GitTreeSourceLoader.loadMainJavaFiles(repoDir, repo.commitSha());
            assertThat(files).as("目标仓库主源码 Java 文件非空: %s", repoKey).isNotEmpty();

            for (GitTreeSourceLoader.LoadedSourceFile file : files) {
                if (needsGenericIndex) {
                    List<ParsedCodeChunk> genericChunks = genericCodeSplitter.split(file.filePath(), "java", file.content());
                    vectorFixture.indexChunks(
                            RetrievalAblationGroup.ChunkingStrategy.GENERIC_LINE_80_15,
                            repo.repoId(),
                            repo.commitSha(),
                            genericChunks
                    );
                }
                if (needsAstVectorIndex || needsAstKeywordIndex) {
                    List<ParsedCodeChunk> astChunks = javaAstCodeParser.parse(file.filePath(), file.content())
                            .orElseGet(() -> genericCodeSplitter.split(file.filePath(), "java", file.content()));
                    if (needsAstVectorIndex) {
                        vectorFixture.indexChunks(
                                RetrievalAblationGroup.ChunkingStrategy.JAVA_AST,
                                repo.repoId(),
                                repo.commitSha(),
                                astChunks
                        );
                    }
                    if (needsAstKeywordIndex) {
                        keywordStore.indexChunks(repo.repoId(), repo.commitSha(), astChunks);
                    }
                }
            }
        }

        RetrievalAblationRunner runner = new RetrievalAblationRunner(
                vectorFixture,
                new RetrievalAblationPorts.RealKeywordSearchAdapter(keywordStore.createKeywordSymbolRetriever()),
                new RetrievalAblationPorts.OfflineRerankFixture(),
                RetrievalAblationRunner.AblationHyperParams.standard()
        );

        RetrievalAblationRunner.AblationExecutionResult execution = runner.run(dataset, selection);
        Map<RetrievalAblationGroup, RetrievalEvalMetrics.GroupMetricsReport> metrics =
                RetrievalEvalMetrics.evaluateAll(execution);

        int expectedRunCount = expectedQuestions.size() * selection.groups().size();
        int actualRunCount = execution.runsByGroup().values().stream().mapToInt(List::size).sum();
        assertThat(actualRunCount).isEqualTo(expectedRunCount);

        int totalFailed = 0;
        int totalDegraded = 0;
        int totalCrossScopeFiltered = 0;
        for (RetrievalAblationGroup group : selection.groups()) {
            RetrievalEvalMetrics.GroupMetricsReport report = metrics.get(group);
            assertThat(report).isNotNull();
            assertThat(report.overall().totalQueries()).isEqualTo(expectedQuestions.size());
            totalFailed += report.overall().failedQueries();
            totalDegraded += report.overall().degradedQueries();
            totalCrossScopeFiltered += report.overall().totalCrossScopeFiltered();
        }
        assertThat(totalFailed).as("离线联调不应产生通道致命失败").isZero();
        assertThat(totalDegraded).as("离线联调不应产生意外降级").isZero();
        assertThat(totalCrossScopeFiltered).as("离线适配器应严格隔离 repoId+commitSha").isZero();

        String disclaimer = "【离线模拟数据声明】本报告基于真实 3 仓历史 Git 树切片与正式 60 题评测集运行，但语义向量路与精排路使用离线确定性词项模拟适配器（OfflineVectorFixture / OfflineRerankFixture），仅用于 1B 全链路联调与框架回归验收，严禁当作真实 BAAI/bge-m3 或 BAAI/bge-reranker-v2-m3 模型评测成绩引用。";
        RetrievalAblationReportWriter.WrittenReportPaths written = RetrievalAblationReportWriter.writeAblationReport(
                DEFAULT_OUTPUT_DIR,
                "offline-full-simulated",
                "OFFLINE_SIMULATED_ADAPTER_FULL_RUN",
                disclaimer,
                execution,
                metrics,
                objectMapper
        );
        assertThat(written.latestJson()).exists();
        assertThat(written.latestMarkdown()).exists();

        JsonNode json = objectMapper.readTree(Files.readString(written.latestJson(), StandardCharsets.UTF_8));
        assertThat(json.path("executionMode").asText()).isEqualTo("OFFLINE_SIMULATED_ADAPTER_FULL_RUN");
        assertThat(json.path("selectedQuestionCount").asInt()).isEqualTo(expectedQuestions.size());
        String md = Files.readString(written.latestMarkdown(), StandardCharsets.UTF_8);
        assertThat(md).contains("OFFLINE_SIMULATED_ADAPTER_FULL_RUN");
        assertThat(md).contains("离线模拟数据声明");

        System.out.println("=== OFFLINE FULL SUITE (SIMULATED ADAPTERS) SUMMARY ===");
        System.out.println("Selected questions: " + expectedQuestions.size()
                + ", groups: " + selection.groups().size()
                + ", total runs: " + actualRunCount);
        System.out.println("Failed: " + totalFailed + ", Degraded: " + totalDegraded
                + ", Cross-scope filtered: " + totalCrossScopeFiltered);
        System.out.println("Reports written to: " + written.latestJson() + " and " + written.latestMarkdown());
    }

    /**
     * 解析并严格校验系统属性筛选参数：任何未知仓库、未知题号、未知实验组或空交集均立即抛出 {@link IllegalArgumentException}。
     */
    static RetrievalAblationRunner.RunSelection parseAndValidateSelection(RetrievalEvalDataset.DatasetDocument dataset,
                                                                          String reposCsv,
                                                                          String questionsCsv,
                                                                          String groupsCsv) {
        Set<String> validRepos = RetrievalEvalDataset.indexRepositories(dataset).keySet();
        Set<String> validQuestionIds = dataset.questions().stream()
                .map(RetrievalEvalDataset.EvalQuestion::id)
                .collect(Collectors.toSet());

        Set<String> selectedRepos = parseCsvSet(reposCsv);
        for (String repo : selectedRepos) {
            if (!validRepos.contains(repo)) {
                throw new IllegalArgumentException("筛选参数包含未知仓库: " + repo + "，有效值: " + validRepos);
            }
        }

        Set<String> selectedQuestionIds = parseCsvSet(questionsCsv);
        for (String qid : selectedQuestionIds) {
            if (!validQuestionIds.contains(qid)) {
                throw new IllegalArgumentException("筛选参数包含未知题目 ID: " + qid);
            }
        }

        List<RetrievalAblationGroup> selectedGroups = RetrievalAblationGroup.parseList(groupsCsv);
        if (selectedGroups.isEmpty()) {
            throw new IllegalArgumentException("实验组筛选结果不能为空");
        }

        long matchedCount = dataset.questions().stream()
                .filter(q -> selectedRepos.isEmpty() || selectedRepos.contains(q.repoKey()))
                .filter(q -> selectedQuestionIds.isEmpty() || selectedQuestionIds.contains(q.id()))
                .count();
        if (matchedCount == 0L) {
            throw new IllegalArgumentException("仓库与题目 ID 筛选条件交集为空，未匹配任何正式评测题目: repos="
                    + selectedRepos + ", questions=" + selectedQuestionIds);
        }

        return new RetrievalAblationRunner.RunSelection(selectedRepos, selectedQuestionIds, selectedGroups);
    }

    private static Set<String> parseCsvSet(String csv) {
        if (csv == null || csv.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(csv.split(","))
                .map(String::trim)
                .filter(s -> !s.isBlank())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }
}

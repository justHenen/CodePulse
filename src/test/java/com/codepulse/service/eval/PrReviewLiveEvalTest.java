package com.codepulse.service.eval;

import com.codepulse.config.AiProperties;
import com.codepulse.config.CodePulseProperties;
import com.codepulse.service.parser.GenericCodeSplitter;
import com.codepulse.service.parser.JavaAstCodeParser;
import com.codepulse.service.qa.LlmChatService;
import com.codepulse.service.review.GitHubPrClient;
import com.codepulse.service.review.PrContextEnricher;
import com.codepulse.service.review.PrReviewEngine;
import com.codepulse.service.review.PrReviewToolExecutor;
import com.codepulse.service.review.UnifiedDiffParser;
import com.codepulse.service.security.AiConcurrencyGuard;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PR 审查真实大模型评测运行器（默认跳过，仅显式开启 {@code -Dcodepulse.eval.live=true} 时执行）。
 * <p>
 * 对比两组受控实验：
 * <ul>
 *     <li>{@code DIFF_ONLY}：调用 {@link PrReviewEngine#review}，仅提供 PR Diff 与脱敏元信息，上下文为空；</li>
 *     <li>{@code AGENT}：调用 {@link PrReviewEngine#reviewWithAgent}，初始上下文同样为空，但挂载基于真实
 *         {@link JavaAstCodeParser}、{@link com.codepulse.service.qa.SourceSnippetService} 与
 *         {@link PrReviewToolExecutor} 的内存基线索引，让模型自主按需反查调用方、被调用方、配置与源码行。</li>
 * </ul>
 * 支持参数：
 * <ul>
 *     <li>{@code -Dcodepulse.eval.live=true}：开启付费大模型真实评测（默认关闭）；</li>
 *     <li>{@code -Dcodepulse.eval.runs=N}：重复运行轮次（默认 1）；</li>
 *     <li>{@code -Dcodepulse.eval.cases=DEF-01,DEF-08,CLN-01}：仅运行指定样例 ID 子集；</li>
 *     <li>{@code -Dcodepulse.eval.reposDir=work/eval}：本地开源仓库浅克隆目录；</li>
 *     <li>{@code -Dcodepulse.eval.model=...}：可选覆盖主推理模型名。</li>
 * </ul>
 */
@EnabledIfSystemProperty(named = "codepulse.eval.live", matches = "true")
class PrReviewLiveEvalTest {

    private static final Logger log = LoggerFactory.getLogger(PrReviewLiveEvalTest.class);
    private static final Map<String, String> DOT_ENV = loadDotEnvIfPresent();

    @Test
    void runLiveDiffOnlyVsAgentEvaluation() throws Exception {
        String apiKey = resolveConfig("siliconflow.api.key", "SILICONFLOW_API_KEY", "");
        assertThat(apiKey)
                .as("启用 live 评测时必须通过环境变量 SILICONFLOW_API_KEY 或 -Dsiliconflow.api.key 提供模型密钥")
                .isNotBlank();

        int runs = Math.max(1, Integer.parseInt(System.getProperty("codepulse.eval.runs", "1").trim()));
        Path reposDir = Path.of(System.getProperty("codepulse.eval.reposDir", "work/eval"));
        Path outputDir = Path.of(System.getProperty("codepulse.eval.outputDir", "target/eval"));
        Set<String> caseFilter = parseCaseFilter(System.getProperty("codepulse.eval.cases", ""));

        ObjectMapper objectMapper = new ObjectMapper();
        List<EvalDatasetLoader.EvalCase> allCases = EvalDatasetLoader.loadDataset(objectMapper);
        List<EvalDatasetLoader.EvalCase> selectedCases = caseFilter.isEmpty()
                ? allCases
                : allCases.stream().filter(c -> caseFilter.contains(c.id())).toList();
        assertThat(selectedCases)
                .as("按 -Dcodepulse.eval.cases 过滤后至少应包含 1 个评测样例")
                .isNotEmpty();

        // 1. 装配真实生产评审引擎（不依赖 Spring 上下文、MySQL 或 Qdrant）
        AiProperties aiProperties = new AiProperties();
        aiProperties.getSiliconflow().setApiKey(apiKey);
        aiProperties.getSiliconflow().setBaseUrl(
                resolveConfig("siliconflow.base.url", "SILICONFLOW_BASE_URL", aiProperties.getSiliconflow().getBaseUrl()));
        aiProperties.getSiliconflow().setChatModel(
                resolveConfig("codepulse.eval.model", "SILICONFLOW_CHAT_MODEL", aiProperties.getSiliconflow().getChatModel()));
        String enableThinkingRaw = resolveConfig("codepulse.eval.enableThinking", "LLM_ENABLE_THINKING", "");
        if (!enableThinkingRaw.isBlank()) {
            aiProperties.getSiliconflow().setEnableThinking(Boolean.parseBoolean(enableThinkingRaw));
        }
        String thinkingBudgetRaw = resolveConfig("codepulse.eval.thinkingBudget", "LLM_THINKING_BUDGET", "");
        if (!thinkingBudgetRaw.isBlank()) {
            aiProperties.getSiliconflow().setThinkingBudget(Integer.parseInt(thinkingBudgetRaw));
        }

        CodePulseProperties codePulseProperties = new CodePulseProperties();
        LlmChatService llmChatService = new LlmChatService(aiProperties, new AiConcurrencyGuard(codePulseProperties));
        PrReviewEngine reviewEngine = new PrReviewEngine(llmChatService, objectMapper);
        UnifiedDiffParser diffParser = new UnifiedDiffParser();

        // 2. 为选定样例预构建内存基线索引（按 repo + baseCommitSha 复用）
        JavaAstCodeParser javaAstCodeParser = new JavaAstCodeParser();
        GenericCodeSplitter genericCodeSplitter = new GenericCodeSplitter();
        InMemoryRepoIndex repoIndex = new InMemoryRepoIndex();
        Map<String, Long> baselineRepoIds = new HashMap<>();
        long nextRepoId = 1L;

        for (EvalDatasetLoader.EvalCase evalCase : selectedCases) {
            String baselineKey = evalCase.repo() + "@" + evalCase.baseCommitSha();
            if (baselineRepoIds.containsKey(baselineKey)) {
                continue;
            }
            Path repoDir = resolveLocalRepoDir(reposDir, evalCase.repo());
            long repoId = nextRepoId++;
            int symbolCount = repoIndex.indexGitCommit(
                    repoDir, repoId, evalCase.repo(), evalCase.baseCommitSha(),
                    javaAstCodeParser, genericCodeSplitter, objectMapper);
            baselineRepoIds.put(baselineKey, repoId);
            log.info("已完成基线索引: baseline={}, repoId={}, symbols={}", baselineKey, repoId, symbolCount);
        }

        PrReviewToolExecutor toolExecutor = repoIndex.createToolExecutor(objectMapper);

        // 3. 按轮次依次运行 DIFF_ONLY 与 AGENT 两组对照实验
        List<EvalMetricsCalculator.RunSummary> diffOnlyRuns = new ArrayList<>(runs);
        List<EvalMetricsCalculator.RunSummary> agentRuns = new ArrayList<>(runs);

        for (int runIndex = 1; runIndex <= runs; runIndex++) {
            log.info("========== 开始第 {}/{} 轮评测（共 {} 样例） ==========", runIndex, runs, selectedCases.size());

            List<EvalMetricsCalculator.CaseOutcome> diffOutcomes = new ArrayList<>(selectedCases.size());
            List<EvalMetricsCalculator.CaseOutcome> agentOutcomes = new ArrayList<>(selectedCases.size());

            for (int i = 0; i < selectedCases.size(); i++) {
                EvalDatasetLoader.EvalCase evalCase = selectedCases.get(i);
                String patchContent = EvalDatasetLoader.loadPatchContent(evalCase);
                List<GitHubPrClient.GitHubPrFile> rawFiles = EvalDatasetLoader.parseGitPatchToPrFiles(patchContent);
                List<UnifiedDiffParser.ParsedDiffFile> diffFiles = diffParser.parseFiles(rawFiles);
                GitHubPrClient.GitHubPrData prData = EvalDatasetLoader.buildPrData(evalCase, rawFiles, 1000 + i);

                // 3.1 DIFF_ONLY 对照组
                diffOutcomes.add(executeDiffOnly(reviewEngine, evalCase, prData, diffFiles));

                // 3.2 AGENT 实验组
                Long repoId = baselineRepoIds.get(evalCase.repo() + "@" + evalCase.baseCommitSha());
                agentOutcomes.add(executeAgent(reviewEngine, toolExecutor, repoId, evalCase, prData, diffFiles));
            }

            diffOnlyRuns.add(EvalMetricsCalculator.summarizeRun(
                    EvalMetricsCalculator.EvalMode.DIFF_ONLY, runIndex, diffOutcomes));
            agentRuns.add(EvalMetricsCalculator.summarizeRun(
                    EvalMetricsCalculator.EvalMode.AGENT, runIndex, agentOutcomes));
        }

        EvalMetricsCalculator.AggregatedModeReport diffAgg =
                EvalMetricsCalculator.aggregateRuns(EvalMetricsCalculator.EvalMode.DIFF_ONLY, diffOnlyRuns);
        EvalMetricsCalculator.AggregatedModeReport agentAgg =
                EvalMetricsCalculator.aggregateRuns(EvalMetricsCalculator.EvalMode.AGENT, agentRuns);

        EvalReportWriter.FullEvalReport fullReport = new EvalReportWriter.FullEvalReport(
                LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME),
                llmChatService.getChatModelName(),
                runs,
                selectedCases.size(),
                diffAgg,
                agentAgg
        );

        Path mdReport = EvalReportWriter.writeReports(outputDir, fullReport, objectMapper);
        log.info("真实评测完成，报告已写入: {}", mdReport.toAbsolutePath());
    }

    private EvalMetricsCalculator.CaseOutcome executeDiffOnly(PrReviewEngine engine,
                                                              EvalDatasetLoader.EvalCase evalCase,
                                                              GitHubPrClient.GitHubPrData prData,
                                                              List<UnifiedDiffParser.ParsedDiffFile> diffFiles) {
        PrContextEnricher.EnrichedPrContext emptyContext =
                new PrContextEnricher.EnrichedPrContext("DIFF_ONLY", null, "", List.of());
        long startNs = System.nanoTime();
        try {
            PrReviewEngine.ReviewEngineResult result = engine.review(prData, diffFiles, emptyContext);
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
            return EvalMetricsCalculator.evaluateSuccess(evalCase, result, latencyMs);
        } catch (Exception ex) {
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
            log.warn("DIFF_ONLY 评测异常并计入失败: caseId={}, reason={}", evalCase.id(), ex.getMessage());
            return EvalMetricsCalculator.evaluateFailure(evalCase, latencyMs, List.of(), ex);
        }
    }

    private EvalMetricsCalculator.CaseOutcome executeAgent(PrReviewEngine engine,
                                                           PrReviewToolExecutor toolExecutor,
                                                           Long repoId,
                                                           EvalDatasetLoader.EvalCase evalCase,
                                                           GitHubPrClient.GitHubPrData prData,
                                                           List<UnifiedDiffParser.ParsedDiffFile> diffFiles) {
        PrContextEnricher.EnrichedPrContext emptyContext =
                new PrContextEnricher.EnrichedPrContext("DIFF_ONLY", repoId, evalCase.baseCommitSha(), List.of());
        PrReviewToolExecutor.AgentToolSession session =
                toolExecutor.openRepositorySession(repoId, evalCase.baseCommitSha(), diffFiles);
        long startNs = System.nanoTime();
        try {
            PrReviewEngine.ReviewEngineResult result =
                    engine.reviewWithAgent(prData, diffFiles, emptyContext, toolExecutor, session);
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
            return EvalMetricsCalculator.evaluateSuccess(evalCase, result, latencyMs);
        } catch (Exception ex) {
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;
            log.warn("AGENT 评测异常并计入失败: caseId={}, reason={}", evalCase.id(), ex.getMessage());
            return EvalMetricsCalculator.evaluateFailure(evalCase, latencyMs, session.getToolTrace(), ex);
        }
    }

    private Path resolveLocalRepoDir(Path reposDir, String repoKey) {
        String shortName = repoKey.contains("/") ? repoKey.substring(repoKey.indexOf('/') + 1) : repoKey;
        Path direct = reposDir.resolve(shortName);
        if (Files.isDirectory(direct)) {
            return direct;
        }
        Path ownerPrefixed = reposDir.resolve(repoKey.replace('/', '_'));
        if (Files.isDirectory(ownerPrefixed)) {
            return ownerPrefixed;
        }
        return direct;
    }

    private Set<String> parseCaseFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private String resolveConfig(String propKey, String envKey, String defaultValue) {
        String prop = System.getProperty(propKey);
        if (prop != null && !prop.isBlank()) {
            return prop.trim();
        }
        String env = System.getenv(envKey);
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        String fromDotEnv = DOT_ENV.get(envKey);
        if (fromDotEnv != null && !fromDotEnv.isBlank()) {
            return fromDotEnv.trim();
        }
        return defaultValue;
    }

    private static Map<String, String> loadDotEnvIfPresent() {
        Path envFile = Path.of(".env");
        if (!Files.isRegularFile(envFile)) {
            return Map.of();
        }
        Map<String, String> map = new HashMap<>();
        try {
            for (String line : Files.readAllLines(envFile)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                int eq = trimmed.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = trimmed.substring(0, eq).trim();
                String val = trimmed.substring(eq + 1).trim();
                if (val.length() >= 2 && ((val.startsWith("\"") && val.endsWith("\"")) || (val.startsWith("'") && val.endsWith("'")))) {
                    val = val.substring(1, val.length() - 1);
                }
                map.put(key, val);
            }
        } catch (Exception ignored) {
            return Map.of();
        }
        return map;
    }
}

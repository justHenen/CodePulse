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
import java.util.function.UnaryOperator;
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
 *     <li>{@code -Dcodepulse.eval.model=...}：可选覆盖主推理模型名（优先级高于 {@code LLM_CHAT_MODEL} 与旧变量 {@code SILICONFLOW_CHAT_MODEL}）；</li>
 *     <li>{@code -Dllm.base.url=...} 与 {@code -Dllm.api.key=...}（或环境变量 {@code LLM_BASE_URL} + {@code LLM_API_KEY}）：可选独立 Chat 网关，成对生效，留空回退硅基流动配置。</li>
 * </ul>
 */
@EnabledIfSystemProperty(named = "codepulse.eval.live", matches = "true")
class PrReviewLiveEvalTest {

    private static final Logger log = LoggerFactory.getLogger(PrReviewLiveEvalTest.class);

    @Test
    void runLiveDiffOnlyVsAgentEvaluation() throws Exception {
        // 1. 装配真实生产评审引擎（不依赖 Spring 上下文、MySQL 或 Qdrant；仅 Live 模式按需读取 .env）
        AiProperties aiProperties = assembleAiProperties(
                System::getProperty,
                System::getenv,
                loadDotEnvIfPresent()
        );
        CodePulseProperties codePulseProperties = new CodePulseProperties();
        LlmChatService llmChatService = new LlmChatService(aiProperties, new AiConcurrencyGuard(codePulseProperties));
        assertThat(llmChatService.isApiKeyConfigured())
                .as("启用 live 评测时必须成对提供独立 Chat 网关（LLM_BASE_URL + LLM_API_KEY），或留空二者并回退提供 SILICONFLOW_API_KEY")
                .isTrue();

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

    /**
     * 按优先级装配 Live 评测所需的 {@link AiProperties}（不直接读取系统环境或 {@code .env}，便于离线单测隔离验证）。
     * <p>
     * 规则：
     * <ul>
     *     <li>独立 Chat 网关：{@code llm.base.url}/{@code LLM_BASE_URL} 与 {@code llm.api.key}/{@code LLM_API_KEY}
     *         按 {@code -D} &gt; 进程环境变量 &gt; {@code dotEnv} 取首个已定义值（显式空白 trim 后仍覆盖低优先级，防止旧密钥串发至新地址）；</li>
     *     <li>回退网关（兼容旧配置）：{@code siliconflow.base.url}/{@code SILICONFLOW_BASE_URL} 与 {@code siliconflow.api.key}/{@code SILICONFLOW_API_KEY}；</li>
     *     <li>主推理模型优先级：显式 {@code -Dcodepulse.eval.model} &gt; 环境变量 {@code LLM_CHAT_MODEL} &gt; 旧环境变量 {@code SILICONFLOW_CHAT_MODEL}
     *         &gt; {@code dotEnv} 中 {@code LLM_CHAT_MODEL} &gt; {@code dotEnv} 中 {@code SILICONFLOW_CHAT_MODEL} &gt; 默认值。</li>
     * </ul>
     *
     * @param propertyLookup JVM 系统属性查询函数
     * @param envLookup      进程环境变量查询函数
     * @param dotEnv         可选 {@code .env} 键值映射（离线测试可传空 Map）
     * @return 装配完成的 {@link AiProperties}
     */
    static AiProperties assembleAiProperties(UnaryOperator<String> propertyLookup,
                                             UnaryOperator<String> envLookup,
                                             Map<String, String> dotEnv) {
        AiProperties aiProperties = new AiProperties();
        aiProperties.getLlm().setBaseUrl(
                resolveDefinedConfig("llm.base.url", "LLM_BASE_URL", "", propertyLookup, envLookup, dotEnv));
        aiProperties.getLlm().setApiKey(
                resolveDefinedConfig("llm.api.key", "LLM_API_KEY", "", propertyLookup, envLookup, dotEnv));
        aiProperties.getSiliconflow().setApiKey(
                resolveConfig("siliconflow.api.key", "SILICONFLOW_API_KEY", "", propertyLookup, envLookup, dotEnv));
        aiProperties.getSiliconflow().setBaseUrl(
                resolveConfig("siliconflow.base.url", "SILICONFLOW_BASE_URL",
                        aiProperties.getSiliconflow().getBaseUrl(), propertyLookup, envLookup, dotEnv));
        aiProperties.getSiliconflow().setChatModel(
                resolveChatModel(aiProperties.getSiliconflow().getChatModel(), propertyLookup, envLookup, dotEnv));
        String enableThinkingRaw = resolveConfig(
                "codepulse.eval.enableThinking", "LLM_ENABLE_THINKING", "", propertyLookup, envLookup, dotEnv);
        if (!enableThinkingRaw.isBlank()) {
            aiProperties.getSiliconflow().setEnableThinking(Boolean.parseBoolean(enableThinkingRaw));
        }
        String thinkingBudgetRaw = resolveConfig(
                "codepulse.eval.thinkingBudget", "LLM_THINKING_BUDGET", "", propertyLookup, envLookup, dotEnv);
        if (!thinkingBudgetRaw.isBlank()) {
            aiProperties.getSiliconflow().setThinkingBudget(Integer.parseInt(thinkingBudgetRaw));
        }
        return aiProperties;
    }

    private static String resolveChatModel(String defaultValue,
                                           UnaryOperator<String> propertyLookup,
                                           UnaryOperator<String> envLookup,
                                           Map<String, String> dotEnv) {
        String prop = propertyLookup != null ? propertyLookup.apply("codepulse.eval.model") : null;
        if (prop != null && !prop.isBlank()) {
            return prop.trim();
        }
        String envLlm = envLookup != null ? envLookup.apply("LLM_CHAT_MODEL") : null;
        if (envLlm != null && !envLlm.isBlank()) {
            return envLlm.trim();
        }
        String envLegacy = envLookup != null ? envLookup.apply("SILICONFLOW_CHAT_MODEL") : null;
        if (envLegacy != null && !envLegacy.isBlank()) {
            return envLegacy.trim();
        }
        if (dotEnv != null) {
            String dotEnvLlm = dotEnv.get("LLM_CHAT_MODEL");
            if (dotEnvLlm != null && !dotEnvLlm.isBlank()) {
                return dotEnvLlm.trim();
            }
            String dotEnvLegacy = dotEnv.get("SILICONFLOW_CHAT_MODEL");
            if (dotEnvLegacy != null && !dotEnvLegacy.isBlank()) {
                return dotEnvLegacy.trim();
            }
        }
        return defaultValue;
    }

    private static String resolveDefinedConfig(String propKey,
                                               String envKey,
                                               String defaultValue,
                                               UnaryOperator<String> propertyLookup,
                                               UnaryOperator<String> envLookup,
                                               Map<String, String> dotEnv) {
        String prop = propertyLookup != null ? propertyLookup.apply(propKey) : null;
        if (prop != null) {
            return prop.trim();
        }
        String env = envLookup != null ? envLookup.apply(envKey) : null;
        if (env != null) {
            return env.trim();
        }
        if (dotEnv != null && dotEnv.containsKey(envKey)) {
            String fromDotEnv = dotEnv.get(envKey);
            return fromDotEnv == null ? "" : fromDotEnv.trim();
        }
        return defaultValue;
    }

    private static String resolveConfig(String propKey,
                                        String envKey,
                                        String defaultValue,
                                        UnaryOperator<String> propertyLookup,
                                        UnaryOperator<String> envLookup,
                                        Map<String, String> dotEnv) {
        String prop = propertyLookup != null ? propertyLookup.apply(propKey) : null;
        if (prop != null && !prop.isBlank()) {
            return prop.trim();
        }
        String env = envLookup != null ? envLookup.apply(envKey) : null;
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        String fromDotEnv = dotEnv != null ? dotEnv.get(envKey) : null;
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

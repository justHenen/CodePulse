package com.codepulse.benchmark.jvm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * CodePulse 2A/2B JVM 性能实验总控编排器。
 * <p>
 * 职责：
 * <ol>
 *     <li>预先在测量外提取真实三仓（HikariCP / Gson / MyBatis-3）主源码与生成合成 L/XL 语料；</li>
 *     <li>以独立 JDK 21 子 JVM fork 执行 T1-T6 全场景矩阵（小场景同 fork 串行节省冷启动，大场景与诊断单独 fork）；</li>
 *     <li>提供单元结果落盘与 {@code target/jvm-benchmark/manifest.json} 断点续跑能力；</li>
 *     <li>对正式测量期解析 GC/Safepoint 日志与 JFR profile 热点，输出原始 JSON、逐次 CSV 与汇总 Markdown 报告。</li>
 * </ol>
 */
public final class JvmBenchmarkOrchestratorMain {

    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private JvmBenchmarkOrchestratorMain() {
    }

    /**
     * 总控入口。
     * <p>
     * 支持可选参数：
     * <ul>
     *     <li>{@code --force}：忽略续跑清单重新执行全部单元；</li>
     *     <li>{@code --units=unit1,unit2}：仅执行指定单元 ID；</li>
     *     <li>{@code --summarize-only}：仅基于已有落盘结果重新生成 CSV 与 Markdown 汇总。</li>
     * </ul>
     *
     * @param args 命令行参数
     * @throws Exception 执行异常
     */
    public static void main(String[] args) throws Exception {
        boolean force = false;
        boolean summarizeOnly = false;
        Set<String> onlyUnits = Set.of();

        for (String arg : args) {
            if ("--force".equalsIgnoreCase(arg)) {
                force = true;
            } else if ("--summarize-only".equalsIgnoreCase(arg)) {
                summarizeOnly = true;
            } else if (arg.startsWith("--units=")) {
                String raw = arg.substring("--units=".length()).trim();
                if (!raw.isBlank()) {
                    onlyUnits = Set.of(raw.split(","));
                }
            }
        }

        Path projectRoot = Path.of("").toAbsolutePath().normalize();
        runSuite(projectRoot, force, summarizeOnly, onlyUnits);
    }

    /**
     * 返回 2B 完整实验场景规格定义表。
     *
     * @return 有序场景规格映射
     */
    public static Map<String, BenchmarkModels.ScenarioSpec> standardScenarioMap() {
        Map<String, BenchmarkModels.ScenarioSpec> map = new LinkedHashMap<>();

        // T1/T2: 三真实主源码 + 合成 L (~10k) / XL (~30k) 全量构建（主配置 G1 512m）
        put(map, new BenchmarkModels.ScenarioSpec(
                "T1_HIKARI_512M", "T1_T2", "真实主源码全量构建 HikariCP (afbb9ddb)",
                BenchmarkCorpusManager.CORPUS_HIKARI_NEW, null, -1, 1, 1, "512m", 2, 5, 3, false));
        put(map, new BenchmarkModels.ScenarioSpec(
                "T1_GSON_512M", "T1_T2", "真实主源码全量构建 Gson (ecaa5711)",
                BenchmarkCorpusManager.CORPUS_GSON_NEW, null, -1, 1, 1, "512m", 2, 5, 3, false));
        put(map, new BenchmarkModels.ScenarioSpec(
                "T1_MYBATIS_512M", "T1_T2", "真实主源码全量构建 MyBatis-3 (bd58d4b1)",
                BenchmarkCorpusManager.CORPUS_MYBATIS_NEW, null, -1, 1, 1, "512m", 2, 5, 3, false));

        // 合成 L (~10k) 跨 256m / 512m / 1g
        put(map, new BenchmarkModels.ScenarioSpec(
                "T2_SYNTH_L_256M", "T1_T2", "合成大语料 L (~10k切片) 全量构建 G1 256m",
                BenchmarkCorpusManager.CORPUS_SYNTHETIC_L, null, -1, 1, 1, "256m", 1, 5, 3, false));
        put(map, new BenchmarkModels.ScenarioSpec(
                "T2_SYNTH_L_512M", "T1_T2", "合成大语料 L (~10k切片) 全量构建 G1 512m",
                BenchmarkCorpusManager.CORPUS_SYNTHETIC_L, null, -1, 1, 1, "512m", 1, 5, 3, false));
        put(map, new BenchmarkModels.ScenarioSpec(
                "T2_SYNTH_L_1G", "T1_T2", "合成大语料 L (~10k切片) 全量构建 G1 1g",
                BenchmarkCorpusManager.CORPUS_SYNTHETIC_L, null, -1, 1, 1, "1g", 1, 5, 3, false));

        // 合成 XL (~30k) 跨 256m / 512m / 1g（观察大负载 256m/512m 边界与可能的 OOM）
        put(map, new BenchmarkModels.ScenarioSpec(
                "T2_SYNTH_XL_256M", "T1_T2", "合成超大语料 XL (~30k切片) 全量构建 G1 256m",
                BenchmarkCorpusManager.CORPUS_SYNTHETIC_XL, null, -1, 1, 1, "256m", 1, 5, 3, false));
        put(map, new BenchmarkModels.ScenarioSpec(
                "T2_SYNTH_XL_512M", "T1_T2", "合成超大语料 XL (~30k切片) 全量构建 G1 512m",
                BenchmarkCorpusManager.CORPUS_SYNTHETIC_XL, null, -1, 1, 1, "512m", 1, 5, 3, false));
        put(map, new BenchmarkModels.ScenarioSpec(
                "T2_SYNTH_XL_1G", "T1_T2", "合成超大语料 XL (~30k切片) 全量构建 G1 1g",
                BenchmarkCorpusManager.CORPUS_SYNTHETIC_XL, null, -1, 1, 1, "1g", 1, 5, 3, false));

        // T3: 真实双 Commit 增量指纹复用（G1 512m）
        put(map, new BenchmarkModels.ScenarioSpec(
                "T3_HIKARI_INC_512M", "T3", "真实增量复用 HikariCP (1b2827ed -> afbb9ddb)",
                BenchmarkCorpusManager.CORPUS_HIKARI_NEW, BenchmarkCorpusManager.CORPUS_HIKARI_OLD, -1, 1, 1, "512m", 2, 5, 3, false));
        put(map, new BenchmarkModels.ScenarioSpec(
                "T3_GSON_INC_512M", "T3", "真实增量复用 Gson (03337640 -> ecaa5711)",
                BenchmarkCorpusManager.CORPUS_GSON_NEW, BenchmarkCorpusManager.CORPUS_GSON_OLD, -1, 1, 1, "512m", 2, 5, 3, false));
        put(map, new BenchmarkModels.ScenarioSpec(
                "T3_MYBATIS_INC_512M", "T3", "真实增量复用 MyBatis-3 (a0f2a954 -> bd58d4b1)",
                BenchmarkCorpusManager.CORPUS_MYBATIS_NEW, BenchmarkCorpusManager.CORPUS_MYBATIS_OLD, -1, 1, 1, "512m", 2, 5, 3, false));

        // T4: 固定 MyBatis-3 (bd58d4b1) 受控复用率 0 / 50 / 90 / 99 / 100%（G1 512m）
        for (int rate : List.of(0, 50, 90, 99, 100)) {
            put(map, new BenchmarkModels.ScenarioSpec(
                    "T4_MYBATIS_REUSE_" + rate + "_512M", "T4",
                    "受控复用率 MyBatis-3 (" + rate + "% 复用)",
                    BenchmarkCorpusManager.CORPUS_MYBATIS_NEW, null, rate, 1, 1, "512m", 2, 5, 3, false));
        }

        // T5: 同负载（2 个任务）单 Worker 串行 vs 双 Worker 并发（MyBatis-3 与 Synthetic-L，G1 512m）
        put(map, new BenchmarkModels.ScenarioSpec(
                "T5_MYBATIS_1W_512M", "T5", "同负载 2 任务单 Worker 串行 MyBatis-3 (512m)",
                BenchmarkCorpusManager.CORPUS_MYBATIS_NEW, null, -1, 1, 2, "512m", 1, 5, 3, false));
        put(map, new BenchmarkModels.ScenarioSpec(
                "T5_MYBATIS_2W_512M", "T5", "同负载 2 任务双 Worker 并发 MyBatis-3 (512m)",
                BenchmarkCorpusManager.CORPUS_MYBATIS_NEW, null, -1, 2, 2, "512m", 1, 5, 3, false));
        put(map, new BenchmarkModels.ScenarioSpec(
                "T5_SYNTH_L_1W_512M", "T5", "同负载 2 任务单 Worker 串行 Synthetic-L (512m)",
                BenchmarkCorpusManager.CORPUS_SYNTHETIC_L, null, -1, 1, 2, "512m", 1, 5, 3, false));
        put(map, new BenchmarkModels.ScenarioSpec(
                "T5_SYNTH_L_2W_512M", "T5", "同负载 2 任务双 Worker 并发 Synthetic-L (512m)",
                BenchmarkCorpusManager.CORPUS_SYNTHETIC_L, null, -1, 2, 2, "512m", 1, 5, 3, false));

        // T6: 同 JVM 连续重复构建观察 GC 后堆与老年代驻留趋势（MyBatis-3 连续 20 轮，G1 512m）
        put(map, new BenchmarkModels.ScenarioSpec(
                "T6_MYBATIS_SOAK_20_512M", "T6", "同 JVM 连续 20 轮重复构建 MyBatis-3 观察 GC 后趋势",
                BenchmarkCorpusManager.CORPUS_MYBATIS_NEW, null, -1, 1, 1, "512m", 2, 20, 1, false));

        // 独立 JFR Profile 诊断单元（与计时运行隔离，避免采样侵入耗时）
        put(map, new BenchmarkModels.ScenarioSpec(
                "DIAG_MYBATIS_FULL_512M", "DIAG", "JFR 诊断 MyBatis-3 全量构建 (512m)",
                BenchmarkCorpusManager.CORPUS_MYBATIS_NEW, null, -1, 1, 1, "512m", 2, 3, 1, true));
        put(map, new BenchmarkModels.ScenarioSpec(
                "DIAG_MYBATIS_REUSE100_512M", "DIAG", "JFR 诊断 MyBatis-3 100% 复用 (512m)",
                BenchmarkCorpusManager.CORPUS_MYBATIS_NEW, null, 100, 1, 1, "512m", 2, 3, 1, true));
        put(map, new BenchmarkModels.ScenarioSpec(
                "DIAG_SYNTH_L_512M", "DIAG", "JFR 诊断 Synthetic-L 全量构建 (512m)",
                BenchmarkCorpusManager.CORPUS_SYNTHETIC_L, null, -1, 1, 1, "512m", 1, 2, 1, true));
        put(map, new BenchmarkModels.ScenarioSpec(
                "DIAG_MYBATIS_2W_512M", "DIAG", "JFR 诊断 MyBatis-3 双 Worker 并发 (512m)",
                BenchmarkCorpusManager.CORPUS_MYBATIS_NEW, null, -1, 2, 2, "512m", 1, 2, 1, true));

        return map;
    }

    /**
     * 构建独立 JVM fork 执行单元计划（小场景同 fork 串行，大场景与诊断独立 fork）。
     *
     * @return 执行单元列表
     */
    public static List<ForkUnitPlan> buildExecutionPlan() {
        List<ForkUnitPlan> plans = new ArrayList<>();

        // 小场景 T1 HikariCP + Gson 以及 T3 HikariCP + Gson 同 fork 串行（3 个独立 JVM）
        for (int f = 1; f <= 3; f++) {
            plans.add(new ForkUnitPlan(
                    "unit-small-t1-t3-512m-f" + f,
                    List.of("T1_HIKARI_512M", "T1_GSON_512M", "T3_HIKARI_INC_512M", "T3_GSON_INC_512M"),
                    "512m", f, false));
        }

        // MyBatis-3 T1 + T3（3 个独立 JVM）
        for (int f = 1; f <= 3; f++) {
            plans.add(new ForkUnitPlan(
                    "unit-mybatis-t1-t3-512m-f" + f,
                    List.of("T1_MYBATIS_512M", "T3_MYBATIS_INC_512M"),
                    "512m", f, false));
        }

        // T4 受控复用率 0/50/90/99/100（每 fork 串行 5 组，共 3 个独立 JVM）
        for (int f = 1; f <= 3; f++) {
            plans.add(new ForkUnitPlan(
                    "unit-t4-reuse-512m-f" + f,
                    List.of("T4_MYBATIS_REUSE_0_512M", "T4_MYBATIS_REUSE_50_512M",
                            "T4_MYBATIS_REUSE_90_512M", "T4_MYBATIS_REUSE_99_512M", "T4_MYBATIS_REUSE_100_512M"),
                    "512m", f, false));
        }

        // T2 合成 L (256m / 512m / 1g，各 3 个独立 JVM)
        for (String heap : List.of("256m", "512m", "1g")) {
            String suffix = heap.toUpperCase(Locale.ROOT);
            for (int f = 1; f <= 3; f++) {
                plans.add(new ForkUnitPlan(
                        "unit-t2-synth-l-" + heap + "-f" + f,
                        List.of("T2_SYNTH_L_" + suffix),
                        heap, f, false));
            }
        }

        // T2 合成 XL (256m / 512m / 1g，各 3 个独立 JVM)
        for (String heap : List.of("256m", "512m", "1g")) {
            String suffix = heap.toUpperCase(Locale.ROOT);
            for (int f = 1; f <= 3; f++) {
                plans.add(new ForkUnitPlan(
                        "unit-t2-synth-xl-" + heap + "-f" + f,
                        List.of("T2_SYNTH_XL_" + suffix),
                        heap, f, false));
            }
        }

        // T5 同负载单/双 Worker 对比（MyBatis-3 与 Synthetic-L，各 3 个独立 JVM）
        for (int f = 1; f <= 3; f++) {
            plans.add(new ForkUnitPlan(
                    "unit-t5-mybatis-1w-512m-f" + f, List.of("T5_MYBATIS_1W_512M"), "512m", f, false));
            plans.add(new ForkUnitPlan(
                    "unit-t5-mybatis-2w-512m-f" + f, List.of("T5_MYBATIS_2W_512M"), "512m", f, false));
            plans.add(new ForkUnitPlan(
                    "unit-t5-synth-l-1w-512m-f" + f, List.of("T5_SYNTH_L_1W_512M"), "512m", f, false));
            plans.add(new ForkUnitPlan(
                    "unit-t5-synth-l-2w-512m-f" + f, List.of("T5_SYNTH_L_2W_512M"), "512m", f, false));
        }

        // T6 连续重复构建（1 个独立 JVM 连续 20 轮）
        plans.add(new ForkUnitPlan(
                "unit-t6-mybatis-soak20-512m-f1", List.of("T6_MYBATIS_SOAK_20_512M"), "512m", 1, false));

        // 独立 JFR 诊断单元（不侵入计时）
        plans.add(new ForkUnitPlan("unit-diag-mybatis-full-512m", List.of("DIAG_MYBATIS_FULL_512M"), "512m", 1, true));
        plans.add(new ForkUnitPlan("unit-diag-mybatis-reuse100-512m", List.of("DIAG_MYBATIS_REUSE100_512M"), "512m", 1, true));
        plans.add(new ForkUnitPlan("unit-diag-synth-l-512m", List.of("DIAG_SYNTH_L_512M"), "512m", 1, true));
        plans.add(new ForkUnitPlan("unit-diag-mybatis-2w-512m", List.of("DIAG_MYBATIS_2W_512M"), "512m", 1, true));

        return plans;
    }

    /**
     * 执行完整 2B 基准套件（支持断点续跑与按单元筛选）并生成全部汇总产物。
     *
     * @param projectRoot   项目根目录
     * @param force         是否强制重跑已完成单元
     * @param summarizeOnly 是否仅重新汇总已有结果
     * @param onlyUnits     可选限定运行的单元 ID 集合（为空则跑全部）
     * @throws Exception 执行异常
     */
    public static void runSuite(Path projectRoot,
                                boolean force,
                                boolean summarizeOnly,
                                Set<String> onlyUnits) throws Exception {
        Path outRoot = projectRoot.resolve("target").resolve("jvm-benchmark");
        Path runsDir = outRoot.resolve("runs");
        Path logsDir = outRoot.resolve("gc-logs");
        Path jfrDir = outRoot.resolve("jfr");
        Path manifestFile = outRoot.resolve("manifest.json");
        Files.createDirectories(runsDir);
        Files.createDirectories(logsDir);
        Files.createDirectories(jfrDir);

        // 1. 预先在测量外提取全部真实与合成语料，确保子进程测量期零语料生成开销
        if (!summarizeOnly) {
            BenchmarkCorpusManager corpusManager = new BenchmarkCorpusManager(projectRoot);
            for (BenchmarkModels.CorpusSpec spec : BenchmarkCorpusManager.standardSpecs().values()) {
                Path dir = corpusManager.ensureCorpusPrepared(spec);
                System.out.println("[Corpus] Ready: " + spec.corpusId() + " -> " + projectRoot.relativize(dir));
            }
        }

        BenchmarkModels.ManifestState manifest = loadOrCreateManifest(manifestFile);
        Map<String, String> statusMap = new LinkedHashMap<>(manifest.unitStatusById());
        Map<String, String> fileMap = new LinkedHashMap<>(manifest.unitResultFileById());

        List<ForkUnitPlan> plans = buildExecutionPlan();
        String javaBin = Path.of(System.getProperty("java.home"), "bin",
                isWindows() ? "java.exe" : "java").toString();
        String classpath = System.getProperty("java.class.path");

        if (!summarizeOnly) {
            for (int i = 0; i < plans.size(); i++) {
                ForkUnitPlan plan = plans.get(i);
                if (!onlyUnits.isEmpty() && !onlyUnits.contains(plan.unitId())) {
                    continue;
                }
                Path unitJson = runsDir.resolve(plan.unitId() + ".json");
                if (!force && Files.isRegularFile(unitJson) && statusMap.containsKey(plan.unitId())) {
                    System.out.printf("[%d/%d] SKIP (resume): %s (%s)%n",
                            i + 1, plans.size(), plan.unitId(), statusMap.get(plan.unitId()));
                    continue;
                }

                System.out.printf("[%d/%d] RUN: %s | heap=%s | diag=%s | scenarios=%s%n",
                        i + 1, plans.size(), plan.unitId(), plan.heapSpec(), plan.diagnosticMode(), plan.scenarioIds());
                BenchmarkModels.UnitRunResult result = executeForkUnit(
                        projectRoot, javaBin, classpath, plan, unitJson, logsDir, jfrDir);
                MAPPER.writeValue(unitJson.toFile(), result);

                statusMap.put(plan.unitId(), result.status());
                fileMap.put(plan.unitId(), projectRoot.relativize(unitJson).toString().replace('\\', '/'));
                saveManifest(manifestFile, statusMap, fileMap);

                System.out.printf("      DONE: %s -> status=%s, exitCode=%d, iters=%d%n",
                        plan.unitId(), result.status(), result.exitCode(), result.iterations().size());
            }
        }

        // 汇总全部已有单元落盘 JSON（并基于现存 .gc.log 用最新解析口径刷新正式窗 GC 摘要）
        List<BenchmarkModels.UnitRunResult> allUnits = refreshGcSummariesFromLogs(projectRoot, loadAllUnitResults(runsDir));
        writeAggregatedArtifacts(outRoot, allUnits);
    }

    private static BenchmarkModels.UnitRunResult executeForkUnit(Path projectRoot,
                                                                 String javaBin,
                                                                 String classpath,
                                                                 ForkUnitPlan plan,
                                                                 Path unitJson,
                                                                 Path logsDir,
                                                                 Path jfrDir) throws Exception {
        Path gcLog = logsDir.resolve(plan.unitId() + ".gc.log");
        Path stderrLog = logsDir.resolve(plan.unitId() + ".stderr.log");
        Path jfrFile = plan.diagnosticMode() ? jfrDir.resolve(plan.unitId() + ".jfr") : null;
        Files.deleteIfExists(gcLog);
        Files.deleteIfExists(stderrLog);
        Files.deleteIfExists(unitJson);
        if (jfrFile != null) {
            Files.deleteIfExists(jfrFile);
        }

        List<String> jvmArgs = new ArrayList<>();
        jvmArgs.add("-Xms" + plan.heapSpec());
        jvmArgs.add("-Xmx" + plan.heapSpec());
        jvmArgs.add("-XX:+UseG1GC");
        jvmArgs.add("-Dfile.encoding=UTF-8");
        jvmArgs.add("-Xlog:gc*,safepoint:file=" + gcLog.toAbsolutePath() + ":time,uptime,level,tags");
        if (plan.diagnosticMode() && jfrFile != null) {
            jvmArgs.add("-XX:StartFlightRecording=filename=" + jfrFile.toAbsolutePath() + ",settings=profile,dumponexit=true");
        }

        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin);
        cmd.addAll(jvmArgs);
        cmd.add("-cp");
        cmd.add(classpath);
        cmd.add(BenchmarkChildWorkerMain.class.getName());
        cmd.add(projectRoot.toAbsolutePath().toString());
        cmd.add(String.join(",", plan.scenarioIds()));
        cmd.add(plan.heapSpec());
        cmd.add(Integer.toString(plan.forkIndex()));
        cmd.add(Boolean.toString(plan.diagnosticMode()));
        cmd.add(unitJson.toAbsolutePath().toString());

        String startedAt = Instant.now().toString();
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(projectRoot.toFile());
        pb.redirectError(stderrLog.toFile());
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);

        Process proc = pb.start();
        boolean finished = proc.waitFor(15, TimeUnit.MINUTES);
        int exitCode;
        if (!finished) {
            proc.destroyForcibly();
            exitCode = -999;
        } else {
            exitCode = proc.exitValue();
        }
        String finishedAt = Instant.now().toString();

        String stderrText = Files.isRegularFile(stderrLog)
                ? Files.readString(stderrLog, StandardCharsets.UTF_8) : "";

        BenchmarkModels.UnitRunResult childResult = null;
        if (Files.isRegularFile(unitJson)) {
            childResult = MAPPER.readValue(unitJson.toFile(), BenchmarkModels.UnitRunResult.class);
        }

        List<BenchmarkModels.IterationRecord> iterations = childResult != null ? childResult.iterations() : List.of();
        String status = childResult != null ? childResult.status() : (exitCode == 0 ? "OK" : "FAILED");
        String errorMsg = childResult != null ? childResult.errorMessage() : "";
        if (exitCode != 0 && "OK".equals(status)) {
            status = stderrText.contains("OutOfMemoryError") ? "OOM" : "FAILED";
            errorMsg = extractFirstErrorLine(stderrText, "子 JVM 异常退出 code=" + exitCode);
        } else if (childResult == null) {
            status = stderrText.contains("OutOfMemoryError") ? "OOM" : "FAILED";
            errorMsg = extractFirstErrorLine(stderrText, "子 JVM 未产出结果文件 code=" + exitCode);
        }

        // 按各场景正式测量窗口解析 GC/Safepoint 日志
        Map<String, BenchmarkModels.GcSummary> gcSummaries = new LinkedHashMap<>();
        for (String scenarioId : plan.scenarioIds()) {
            List<BenchmarkModels.IterationRecord> measureIters = iterations.stream()
                    .filter(it -> scenarioId.equals(it.scenarioId()) && "MEASURE".equals(it.phase()))
                    .toList();
            if (!measureIters.isEmpty()) {
                double winStart = measureIters.stream().mapToDouble(BenchmarkModels.IterationRecord::uptimeStartSec).min().orElse(0.0d);
                double winEnd = measureIters.stream().mapToDouble(BenchmarkModels.IterationRecord::uptimeEndSec).max().orElse(0.0d);
                gcSummaries.put(scenarioId, GcAndJfrAnalyzer.parseGcLog(gcLog, winStart, winEnd));
            }
        }

        // 若为诊断模式，按 PhaseMarker(MEASURE) 读取真实 JFR 热点
        Map<String, BenchmarkModels.JfrHotspotSummary> jfrSummaries = new LinkedHashMap<>();
        if (plan.diagnosticMode() && jfrFile != null && Files.isRegularFile(jfrFile)) {
            for (String scenarioId : plan.scenarioIds()) {
                jfrSummaries.put(scenarioId, GcAndJfrAnalyzer.analyzeJfr(jfrFile, scenarioId, 12));
            }
        }

        return new BenchmarkModels.UnitRunResult(
                plan.unitId(),
                plan.scenarioIds(),
                plan.heapSpec(),
                plan.forkIndex(),
                plan.diagnosticMode(),
                jvmArgs,
                exitCode,
                status,
                errorMsg,
                projectRoot.relativize(gcLog).toString().replace('\\', '/'),
                jfrFile != null && Files.isRegularFile(jfrFile)
                        ? projectRoot.relativize(jfrFile).toString().replace('\\', '/') : "",
                iterations,
                gcSummaries,
                jfrSummaries,
                childResult != null ? childResult.startedAtIso() : startedAt,
                childResult != null ? childResult.finishedAtIso() : finishedAt
        );
    }

    private static void writeAggregatedArtifacts(Path outRoot, List<BenchmarkModels.UnitRunResult> units) throws IOException {
        Map<String, BenchmarkModels.ScenarioSpec> scenarioMap = standardScenarioMap();

        // 1. 逐次原始 CSV
        Path csvFile = outRoot.resolve("raw-iterations.csv");
        StringBuilder csv = new StringBuilder();
        csv.append("unitId,diagnosticMode,scenarioId,heapSpec,forkIndex,iteration,phase,workerCount,tasksExecuted,status,")
                .append("elapsedMs,perTaskMeanMs,throughputChunksPerSec,fileCount,chunkCount,totalChunksProcessed,")
                .append("embeddingTextBuiltCount,embeddingTextBuiltChars,reusedChunkCount,embeddedChunkCount,embeddedChars,")
                .append("embeddingBatches,qdrantBatches,qdrantSerializedBytes,mysqlBatches,mysqlRows,")
                .append("threadAllocatedBytes,sampledHeapPeakBytes,heapUsedBeforeBytes,heapUsedAfterBytes,oldGenUsedAfterBytes,")
                .append("gcCountDelta,gcTimeMsDelta,gcMaxPauseMs,lastPostGcHeapBytes,lastPostGcOldGenBytes,uptimeStartSec,uptimeEndSec,errorMessage\n");

        Map<String, List<BenchmarkModels.IterationRecord>> measureByScenario = new LinkedHashMap<>();
        for (String id : scenarioMap.keySet()) {
            measureByScenario.put(id, new ArrayList<>());
        }
        Map<String, List<BenchmarkModels.GcSummary>> gcByScenario = new LinkedHashMap<>();
        Map<String, BenchmarkModels.JfrHotspotSummary> jfrByScenario = new LinkedHashMap<>();

        for (BenchmarkModels.UnitRunResult unit : units) {
            for (BenchmarkModels.IterationRecord r : unit.iterations()) {
                csv.append(csvEscape(unit.unitId())).append(',')
                        .append(unit.diagnosticMode()).append(',')
                        .append(csvEscape(r.scenarioId())).append(',')
                        .append(csvEscape(r.heapSpec())).append(',')
                        .append(r.forkIndex()).append(',')
                        .append(r.iteration()).append(',')
                        .append(csvEscape(r.phase())).append(',')
                        .append(r.workerCount()).append(',')
                        .append(r.tasksExecuted()).append(',')
                        .append(csvEscape(r.status())).append(',')
                        .append(r.elapsedMs()).append(',')
                        .append(r.perTaskMeanMs()).append(',')
                        .append(r.throughputChunksPerSec()).append(',')
                        .append(r.fileCount()).append(',')
                        .append(r.chunkCount()).append(',')
                        .append(r.totalChunksProcessed()).append(',')
                        .append(r.embeddingTextBuiltCount()).append(',')
                        .append(r.embeddingTextBuiltChars()).append(',')
                        .append(r.reusedChunkCount()).append(',')
                        .append(r.embeddedChunkCount()).append(',')
                        .append(r.embeddedChars()).append(',')
                        .append(r.embeddingBatches()).append(',')
                        .append(r.qdrantBatches()).append(',')
                        .append(r.qdrantSerializedBytes()).append(',')
                        .append(r.mysqlBatches()).append(',')
                        .append(r.mysqlRows()).append(',')
                        .append(r.threadAllocatedBytes()).append(',')
                        .append(r.sampledHeapPeakBytes()).append(',')
                        .append(r.heapUsedBeforeBytes()).append(',')
                        .append(r.heapUsedAfterBytes()).append(',')
                        .append(r.oldGenUsedAfterBytes()).append(',')
                        .append(r.gcCountDelta()).append(',')
                        .append(r.gcTimeMsDelta()).append(',')
                        .append(r.gcMaxPauseMs()).append(',')
                        .append(r.lastPostGcHeapBytes()).append(',')
                        .append(r.lastPostGcOldGenBytes()).append(',')
                        .append(r.uptimeStartSec()).append(',')
                        .append(r.uptimeEndSec()).append(',')
                        .append(csvEscape(r.errorMessage())).append('\n');

                if ("MEASURE".equals(r.phase())) {
                    measureByScenario.computeIfAbsent(r.scenarioId(), k -> new ArrayList<>()).add(r);
                }
            }
            if (unit.gcSummaries() != null) {
                for (Map.Entry<String, BenchmarkModels.GcSummary> e : unit.gcSummaries().entrySet()) {
                    gcByScenario.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).add(e.getValue());
                }
            }
            if (unit.jfrSummaries() != null) {
                jfrByScenario.putAll(unit.jfrSummaries());
            }
        }
        Files.writeString(csvFile, csv.toString(), StandardCharsets.UTF_8);

        // 2. 场景聚合统计
        List<BenchmarkModels.ScenarioAggregate> aggregates = new ArrayList<>();
        for (BenchmarkModels.ScenarioSpec spec : scenarioMap.values()) {
            List<BenchmarkModels.IterationRecord> recs = measureByScenario.getOrDefault(spec.scenarioId(), List.of());
            List<BenchmarkModels.IterationRecord> okRecs = recs.stream()
                    .filter(r -> "OK".equals(r.status())).toList();
            int oomCount = (int) recs.stream().filter(r -> "OOM".equals(r.status())).count();
            int failedCount = (int) recs.stream().filter(r -> "FAILED".equals(r.status())).count();

            // 若单元在预热阶段就 OOM，导致 MEASURE 为空，也从单元级状态补记 OOM
            if (recs.isEmpty()) {
                for (BenchmarkModels.UnitRunResult u : units) {
                    if (u.scenarioIds().contains(spec.scenarioId())) {
                        if ("OOM".equals(u.status())) {
                            oomCount++;
                        } else if ("FAILED".equals(u.status())) {
                            failedCount++;
                        }
                    }
                }
            }

            List<Double> elapsed = okRecs.stream().map(BenchmarkModels.IterationRecord::elapsedMs).toList();
            List<Double> perTask = okRecs.stream().map(BenchmarkModels.IterationRecord::perTaskMeanMs).toList();
            List<Double> throughput = okRecs.stream().map(BenchmarkModels.IterationRecord::throughputChunksPerSec).toList();
            List<Double> allocMb = okRecs.stream().map(r -> r.threadAllocatedBytes() / (1024.0d * 1024.0d)).toList();
            List<Double> peakHeapMb = okRecs.stream().map(r -> r.sampledHeapPeakBytes() / (1024.0d * 1024.0d)).toList();
            List<Double> gcCount = okRecs.stream().map(r -> (double) r.gcCountDelta()).toList();
            List<Double> gcTime = okRecs.stream().map(r -> (double) r.gcTimeMsDelta()).toList();
            List<Double> postHeapMb = okRecs.stream().filter(r -> r.lastPostGcHeapBytes() > 0L)
                    .map(r -> r.lastPostGcHeapBytes() / (1024.0d * 1024.0d)).toList();
            List<Double> postOldMb = okRecs.stream().filter(r -> r.lastPostGcOldGenBytes() >= 0L)
                    .map(r -> r.lastPostGcOldGenBytes() / (1024.0d * 1024.0d)).toList();

            double maxGcPause = okRecs.stream().mapToDouble(BenchmarkModels.IterationRecord::gcMaxPauseMs).max().orElse(0.0d);
            int chunkCount = okRecs.isEmpty() ? 0 : okRecs.get(0).chunkCount();
            long medBuiltTexts = Math.round(GcAndJfrAnalyzer.median(
                    okRecs.stream().map(r -> (double) r.embeddingTextBuiltCount()).toList()));
            long medBuiltChars = Math.round(GcAndJfrAnalyzer.median(
                    okRecs.stream().map(r -> (double) r.embeddingTextBuiltChars()).toList()));
            long medReused = Math.round(GcAndJfrAnalyzer.median(
                    okRecs.stream().map(r -> (double) r.reusedChunkCount()).toList()));
            long medEmbedded = Math.round(GcAndJfrAnalyzer.median(
                    okRecs.stream().map(r -> (double) r.embeddedChunkCount()).toList()));
            double medQdrantMb = GcAndJfrAnalyzer.median(
                    okRecs.stream().map(r -> r.qdrantSerializedBytes() / (1024.0d * 1024.0d)).toList());
            double reusePct = medBuiltTexts > 0 ? (medReused * 100.0d) / medBuiltTexts : 0.0d;

            double medPostHeap = postHeapMb.isEmpty() ? -1.0d : round2(GcAndJfrAnalyzer.median(postHeapMb));
            double medPostOld = postOldMb.isEmpty() ? -1.0d : round2(GcAndJfrAnalyzer.median(postOldMb));
            aggregates.add(new BenchmarkModels.ScenarioAggregate(
                    spec.scenarioId(),
                    spec.group(),
                    spec.description(),
                    spec.heapSpec(),
                    spec.workerCount(),
                    spec.tasksPerIteration(),
                    spec.forks() * spec.measureIterations(),
                    okRecs.size(),
                    oomCount,
                    failedCount,
                    chunkCount,
                    round2(reusePct),
                    round2(GcAndJfrAnalyzer.median(elapsed)),
                    round2(GcAndJfrAnalyzer.iqr(elapsed)),
                    round2(elapsed.isEmpty() ? 0.0d : Collections.min(elapsed)),
                    round2(elapsed.isEmpty() ? 0.0d : Collections.max(elapsed)),
                    round2(GcAndJfrAnalyzer.median(perTask)),
                    round2(GcAndJfrAnalyzer.median(throughput)),
                    round2(GcAndJfrAnalyzer.median(allocMb)),
                    round2(GcAndJfrAnalyzer.iqr(allocMb)),
                    round2(GcAndJfrAnalyzer.median(peakHeapMb)),
                    round2(peakHeapMb.isEmpty() ? 0.0d : Collections.max(peakHeapMb)),
                    round2(GcAndJfrAnalyzer.median(gcCount)),
                    round2(GcAndJfrAnalyzer.median(gcTime)),
                    round2(maxGcPause),
                    medPostHeap,
                    medPostOld,
                    medBuiltTexts,
                    medBuiltChars,
                    medReused,
                    medEmbedded,
                    round2(medQdrantMb)
            ));
        }

        Map<String, Object> summaryPayload = new LinkedHashMap<>();
        summaryPayload.put("generatedAtIso", Instant.now().toString());
        summaryPayload.put("javaVersion", System.getProperty("java.version"));
        summaryPayload.put("osName", System.getProperty("os.name"));
        summaryPayload.put("availableProcessors", Runtime.getRuntime().availableProcessors());
        summaryPayload.put("aggregates", aggregates);
        summaryPayload.put("gcByScenario", gcByScenario);
        summaryPayload.put("jfrByScenario", jfrByScenario);

        MAPPER.writeValue(outRoot.resolve("summary.json").toFile(), summaryPayload);
        Files.writeString(outRoot.resolve("summary-report.md"),
                renderMarkdownSummary(aggregates, gcByScenario, jfrByScenario, measureByScenario),
                StandardCharsets.UTF_8);
    }

    private static String renderMarkdownSummary(List<BenchmarkModels.ScenarioAggregate> aggregates,
                                                Map<String, List<BenchmarkModels.GcSummary>> gcByScenario,
                                                Map<String, BenchmarkModels.JfrHotspotSummary> jfrByScenario,
                                                Map<String, List<BenchmarkModels.IterationRecord>> measureByScenario) {
        StringBuilder md = new StringBuilder();
        md.append("# CodePulse 2B JVM 基线实测汇总（自动生成）\n\n");
        md.append("- 生成时间：").append(Instant.now()).append("\n");
        md.append("- JDK：").append(System.getProperty("java.version"))
                .append(" | OS：").append(System.getProperty("os.name"))
                .append(" | 逻辑 CPU：").append(Runtime.getRuntime().availableProcessors()).append("\n\n");

        md.append("## 1. 全场景实测汇总表（正式测量期中位数与离散度）\n\n");
        md.append("| 场景 ID | 堆配置 | 样本(OK/期望/OOM) | 切片数 | 复用率% | 整轮中位耗时ms (IQR) | 耗时范围ms | 整轮吞吐(片/s) | 整轮分配MiB / 每任务MiB | 采样堆峰MiB(中位/最大) | GC次/轮 | JMX GC毫秒/轮 | JMX最大停顿ms | GC后堆/老年代MiB(缺测标N/A) | 文本构建数/复用数/嵌入数 | Qdrant JSON MiB |\n");
        md.append("| :--- | :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n");
        for (BenchmarkModels.ScenarioAggregate a : aggregates) {
            double perTaskAlloc = a.tasksPerIteration() > 0 ? a.medianAllocMb() / a.tasksPerIteration() : a.medianAllocMb();
            String postGcCell = (a.medianPostGcHeapMb() < 0.0d)
                    ? "N/A / N/A"
                    : String.format(Locale.ROOT, "%.1f / %s",
                    a.medianPostGcHeapMb(),
                    a.medianPostGcOldGenMb() < 0.0d ? "N/A" : String.format(Locale.ROOT, "%.1f", a.medianPostGcOldGenMb()));
            md.append(String.format(Locale.ROOT,
                    "| %s | %s | %d/%d/%d | %d | %.1f%% | %.1f (%.1f) | %.1f-%.1f | %.1f | %.1f / %.1f | %.1f / %.1f | %.1f | %.1f | %.1f | %s | %d / %d / %d | %.2f |\n",
                    a.scenarioId(), a.heapSpec(), a.okSamples(), a.expectedSamples(), a.oomSamples(),
                    a.chunkCount(), a.reuseRatePercent(),
                    a.medianElapsedMs(), a.iqrElapsedMs(), a.minElapsedMs(), a.maxElapsedMs(),
                    a.medianThroughputChunksPerSec(),
                    a.medianAllocMb(), perTaskAlloc,
                    a.medianSampledPeakHeapMb(), a.maxSampledPeakHeapMb(),
                    a.medianGcCountPerIter(), a.medianGcTimeMsPerIter(), a.maxGcPauseMs(),
                    postGcCell,
                    a.medianBuiltTexts(), a.medianReusedChunks(), a.medianEmbeddedChunks(),
                    a.medianQdrantJsonMb()));
        }

        md.append("\n## 2. GC 与 Safepoint 日志汇总（正式测量时间窗，含 Remark/Cleanup 与按 GC ID 去重）\n\n");
        md.append("| 场景 ID | Fork数 | Young GC | Mixed GC | Full GC | Remark/Cleanup | 总Pause次 | Humongous(去重ID) | EvacFail(去重ID) | GC停顿累计ms | 最大GC停顿ms | GC后堆中位MiB | Safepoint总次 | Safepoint累计ms |\n");
        md.append("| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n");
        for (Map.Entry<String, List<BenchmarkModels.GcSummary>> entry : gcByScenario.entrySet()) {
            List<BenchmarkModels.GcSummary> list = entry.getValue();
            int y = list.stream().mapToInt(BenchmarkModels.GcSummary::youngGcCount).sum();
            int m = list.stream().mapToInt(BenchmarkModels.GcSummary::mixedGcCount).sum();
            int f = list.stream().mapToInt(BenchmarkModels.GcSummary::fullGcCount).sum();
            int rc = list.stream().mapToInt(BenchmarkModels.GcSummary::remarkCleanupPauseCount).sum();
            int tot = list.stream().mapToInt(BenchmarkModels.GcSummary::totalGcCount).sum();
            int hum = list.stream().mapToInt(BenchmarkModels.GcSummary::humongousTriggerGcIds).sum();
            int ef = list.stream().mapToInt(BenchmarkModels.GcSummary::evacuationFailureGcIds).sum();
            double totPause = list.stream().mapToDouble(BenchmarkModels.GcSummary::totalGcPauseMs).sum();
            double maxPause = list.stream().mapToDouble(BenchmarkModels.GcSummary::maxGcPauseMs).max().orElse(0.0d);
            double medPost = GcAndJfrAnalyzer.median(list.stream().map(BenchmarkModels.GcSummary::medianPostGcHeapMb).toList());
            int spCnt = list.stream().mapToInt(BenchmarkModels.GcSummary::safepointCount).sum();
            double spTot = list.stream().mapToDouble(BenchmarkModels.GcSummary::safepointTotalMs).sum();
            md.append(String.format(Locale.ROOT,
                    "| %s | %d | %d | %d | %d | %d | %d | %d | %d | %.2f | %.2f | %.1f | %d | %.2f |\n",
                    entry.getKey(), list.size(), y, m, f, rc, tot, hum, ef, totPause, maxPause, medPost, spCnt, spTot));
        }

        md.append("\n## 3. T6 连续 20 轮重复构建 GC 后堆与老年代趋势\n\n");
        List<BenchmarkModels.IterationRecord> soak = measureByScenario.getOrDefault("T6_MYBATIS_SOAK_20_512M", List.of());
        if (!soak.isEmpty()) {
            md.append("| 轮次 | 耗时ms | 线程分配MB | 采样堆峰MB | GC次数 | GC耗时ms | 末次GC后堆MB | 末次GC后老年代MB | 轮末老年代MB |\n");
            md.append("| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n");
            for (BenchmarkModels.IterationRecord r : soak) {
                md.append(String.format(Locale.ROOT,
                        "| %d | %.1f | %.1f | %.1f | %d | %d | %.1f | %.1f | %.1f |\n",
                        r.iteration(), r.elapsedMs(),
                        r.threadAllocatedBytes() / (1024.0d * 1024.0d),
                        r.sampledHeapPeakBytes() / (1024.0d * 1024.0d),
                        r.gcCountDelta(), r.gcTimeMsDelta(),
                        r.lastPostGcHeapBytes() > 0 ? r.lastPostGcHeapBytes() / (1024.0d * 1024.0d) : -1.0d,
                        r.lastPostGcOldGenBytes() >= 0 ? r.lastPostGcOldGenBytes() / (1024.0d * 1024.0d) : -1.0d,
                        r.oldGenUsedAfterBytes() >= 0 ? r.oldGenUsedAfterBytes() / (1024.0d * 1024.0d) : -1.0d));
            }
        }

        md.append("\n## 4. 独立 JFR Profile 诊断热点（仅正式测量时间窗）\n\n");
        for (BenchmarkModels.JfrHotspotSummary jfr : jfrByScenario.values()) {
            md.append("### ").append(jfr.scenarioId()).append("\n");
            md.append(String.format(Locale.ROOT,
                    "- JFR 文件：`%s` | 正式窗口数：%d | 分配采样数：%d（采样权重估算 %.1f MB） | CPU 采样数：%d\n\n",
                    jfr.jfrFile(), jfr.measureMarkerCount(), jfr.totalAllocSamples(),
                    jfr.totalSampledAllocBytes() / (1024.0d * 1024.0d), jfr.totalCpuSamples()));

            md.append("**Top 分配调用栈（采样权重估算）**\n\n");
            for (BenchmarkModels.StackHotspot h : jfr.topAllocStacks()) {
                md.append(String.format(Locale.ROOT, "- `%.1f%%` (%.1f MB, %d samples) `%s`\n",
                        h.ratio() * 100.0d, h.weight() / (1024.0d * 1024.0d), h.count(), h.label()));
            }
            md.append("\n**Top 分配对象类型**\n\n");
            for (BenchmarkModels.StackHotspot h : jfr.topAllocClasses().stream().limit(8).toList()) {
                md.append(String.format(Locale.ROOT, "- `%.1f%%` (%.1f MB, %d samples) `%s`\n",
                        h.ratio() * 100.0d, h.weight() / (1024.0d * 1024.0d), h.count(), h.label()));
            }
            md.append("\n**Top CPU 热点调用栈**\n\n");
            for (BenchmarkModels.StackHotspot h : jfr.topCpuStacks()) {
                md.append(String.format(Locale.ROOT, "- `%.1f%%` (%d samples) `%s`\n",
                        h.ratio() * 100.0d, h.count(), h.label()));
            }
            md.append("\n");
        }
        return md.toString();
    }

    private static List<BenchmarkModels.UnitRunResult> refreshGcSummariesFromLogs(
            Path projectRoot, List<BenchmarkModels.UnitRunResult> units) {
        List<BenchmarkModels.UnitRunResult> refreshed = new ArrayList<>(units.size());
        for (BenchmarkModels.UnitRunResult u : units) {
            if (u.gcLogPath() == null || u.gcLogPath().isBlank()) {
                refreshed.add(u);
                continue;
            }
            Path gcLog = projectRoot.resolve(u.gcLogPath()).normalize();
            if (!Files.isRegularFile(gcLog)) {
                refreshed.add(u);
                continue;
            }
            Map<String, BenchmarkModels.GcSummary> updated = new LinkedHashMap<>();
            for (String scenarioId : u.scenarioIds()) {
                List<BenchmarkModels.IterationRecord> measureIters = u.iterations().stream()
                        .filter(it -> scenarioId.equals(it.scenarioId()) && "MEASURE".equals(it.phase()))
                        .toList();
                if (!measureIters.isEmpty()) {
                    double winStart = measureIters.stream().mapToDouble(BenchmarkModels.IterationRecord::uptimeStartSec).min().orElse(0.0d);
                    double winEnd = measureIters.stream().mapToDouble(BenchmarkModels.IterationRecord::uptimeEndSec).max().orElse(0.0d);
                    updated.put(scenarioId, GcAndJfrAnalyzer.parseGcLog(gcLog, winStart, winEnd));
                }
            }
            refreshed.add(new BenchmarkModels.UnitRunResult(
                    u.unitId(), u.scenarioIds(), u.heapSpec(), u.forkIndex(), u.diagnosticMode(),
                    u.jvmArgs(), u.exitCode(), u.status(), u.errorMessage(), u.gcLogPath(), u.jfrPath(),
                    u.iterations(), updated, u.jfrSummaries(), u.startedAtIso(), u.finishedAtIso()));
        }
        return refreshed;
    }

    private static List<BenchmarkModels.UnitRunResult> loadAllUnitResults(Path runsDir) throws IOException {
        if (!Files.isDirectory(runsDir)) {
            return List.of();
        }
        List<Path> jsonFiles;
        try (var stream = Files.list(runsDir)) {
            jsonFiles = stream.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted()
                    .collect(Collectors.toList());
        }
        List<BenchmarkModels.UnitRunResult> results = new ArrayList<>(jsonFiles.size());
        for (Path p : jsonFiles) {
            results.add(MAPPER.readValue(p.toFile(), BenchmarkModels.UnitRunResult.class));
        }
        return results;
    }

    private static BenchmarkModels.ManifestState loadOrCreateManifest(Path manifestFile) throws IOException {
        if (Files.isRegularFile(manifestFile)) {
            return MAPPER.readValue(manifestFile.toFile(), BenchmarkModels.ManifestState.class);
        }
        return new BenchmarkModels.ManifestState("2A-v1", Instant.now().toString(), Map.of(), Map.of());
    }

    private static void saveManifest(Path manifestFile,
                                     Map<String, String> statusMap,
                                     Map<String, String> fileMap) throws IOException {
        BenchmarkModels.ManifestState state = new BenchmarkModels.ManifestState(
                "2A-v1", Instant.now().toString(), statusMap, fileMap);
        MAPPER.writeValue(manifestFile.toFile(), state);
    }

    private static String extractFirstErrorLine(String stderr, String fallback) {
        if (stderr == null || stderr.isBlank()) {
            return fallback;
        }
        for (String line : stderr.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.contains("OutOfMemoryError") || trimmed.contains("Exception") || trimmed.contains("Error")) {
                return trimmed.length() > 300 ? trimmed.substring(0, 300) : trimmed;
            }
        }
        return fallback;
    }

    private static String csvEscape(String value) {
        if (value == null) {
            return "";
        }
        if (value.contains(",") || value.contains("\"") || value.contains("\n")) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }

    private static void put(Map<String, BenchmarkModels.ScenarioSpec> map, BenchmarkModels.ScenarioSpec spec) {
        map.put(spec.scenarioId(), spec);
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static double round2(double v) {
        return Math.round(v * 100.0d) / 100.0d;
    }

    /**
     * 单个独立 JVM fork 执行单元计划。
     *
     * @param unitId         单元唯一 ID
     * @param scenarioIds    本 fork 串行执行的场景 ID 列表
     * @param heapSpec       堆大小配置（如 {@code 512m}）
     * @param forkIndex      fork 序号
     * @param diagnosticMode 是否启用 JFR profile 诊断模式
     */
    public record ForkUnitPlan(
            String unitId,
            List<String> scenarioIds,
            String heapSpec,
            int forkIndex,
            boolean diagnosticMode
    ) {
    }
}

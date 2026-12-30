package com.codepulse.benchmark.jvm;

import com.codepulse.service.vector.CodeVectorPoint;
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
 * 2C P0 Qdrant 向量写入序列化专项对照实验总控编排器。
 * <p>
 * 实验产物严格落盘至 {@code target/jvm-serialization/}，绝不覆盖 2A/2B 位于 {@code target/jvm-benchmark/} 的任何基线产物。
 * <p>
 * 编排内容：
 * <ol>
 *     <li>独立于计时执行逐点、逐批新旧语义与请求数等价校验（MyBatis-3 3064 与 Synthetic-L 10002 × 64/32/16）；</li>
 *     <li>在 G1 JDK 21 {@code -Xms512m -Xmx512m} 下以打散交错次序运行 A-F 六组（每组 3 独立 fork × 预热后 5 正式迭代）；</li>
 *     <li>运行同批（64）A vs D 独立 JFR Profile 诊断单元（隔离计时）；</li>
 *     <li>运行大负载 Synthetic-L（10002 切片）端到端 {@code RepoIndexPipelineService} A64 vs D64 对照（3 独立 fork × 5 正式迭代，交错次序）；</li>
 *     <li>按正式测量时间窗解析 {@code -Xlog:gc*,safepoint} 与 JFR 事件，输出可复核的原始逐轮 CSV、JSON 与 Markdown 汇总报告。</li>
 * </ol>
 */
public final class QdrantSerializationBenchmarkOrchestratorMain {

    /**
     * P0 实验产物相对目录（独立于 2A/2B 的 {@code target/jvm-benchmark}）。
     */
    public static final String OUTPUT_DIR_RELATIVE = "target/jvm-serialization";

    /**
     * MyBatis-3 主源码固定切片数。
     */
    public static final int MYBATIS_EXPECTED_POINTS = 3064;

    /**
     * 合成 L 语料固定切片数。
     */
    public static final int SYNTH_L_EXPECTED_POINTS = 10002;

    private static final String HEAP_SPEC = "512m";
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private QdrantSerializationBenchmarkOrchestratorMain() {
    }

    /**
     * 总控 CLI 入口。
     *
     * @param args 支持 {@code --force}、{@code --summarize-only}、{@code --units=id1,id2}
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
     * 构建打散交错次序的完整 P0 独立 fork 执行计划。
     * <p>
     * 固定确定性置换保证 3 轮 fork 中 A-F 六组充分交错，降低热节流或宿主机背景负载漂移对单组造成的系统偏差。
     *
     * @return 有序执行单元列表
     */
    public static List<ForkUnitPlan> buildExecutionPlan() {
        Map<String, GroupSpec> groups = standardGroupMap();
        List<ForkUnitPlan> plans = new ArrayList<>();
        int order = 0;

        // 1. MyBatis-3 (3,064 点) A-F：3 轮打散交错（18 个独立 fork）
        List<List<String>> mybatisRounds = List.of(
                List.of("A", "D", "B", "E", "C", "F"),
                List.of("E", "C", "F", "A", "D", "B"),
                List.of("F", "B", "D", "C", "A", "E")
        );
        for (int round = 0; round < mybatisRounds.size(); round++) {
            int forkIdx = round + 1;
            for (String gKey : mybatisRounds.get(round)) {
                GroupSpec g = groups.get(gKey);
                order++;
                plans.add(new ForkUnitPlan(
                        "unit-p0-mybatis-" + g.groupId().toLowerCase(Locale.ROOT) + "-b" + g.batchSize() + "-f" + forkIdx,
                        order,
                        "STAGE_SERIALIZATION",
                        g.groupId(),
                        g.mode(),
                        g.batchSize(),
                        "MYBATIS_3064",
                        BenchmarkCorpusManager.CORPUS_MYBATIS_NEW,
                        MYBATIS_EXPECTED_POINTS,
                        HEAP_SPEC,
                        forkIdx,
                        3,
                        5,
                        false
                ));
            }
        }

        // 2. Synthetic-L (10,002 点) A-F：3 轮打散交错（18 个独立 fork，跨轮边界不重复同组）
        List<List<String>> synthRounds = List.of(
                List.of("D", "A", "E", "B", "F", "C"),
                List.of("F", "C", "A", "D", "B", "E"),
                List.of("B", "E", "C", "F", "D", "A")
        );
        for (int round = 0; round < synthRounds.size(); round++) {
            int forkIdx = round + 1;
            for (String gKey : synthRounds.get(round)) {
                GroupSpec g = groups.get(gKey);
                order++;
                plans.add(new ForkUnitPlan(
                        "unit-p0-synthl-" + g.groupId().toLowerCase(Locale.ROOT) + "-b" + g.batchSize() + "-f" + forkIdx,
                        order,
                        "STAGE_SERIALIZATION",
                        g.groupId(),
                        g.mode(),
                        g.batchSize(),
                        "SYNTH_L_10002",
                        BenchmarkCorpusManager.CORPUS_SYNTHETIC_L,
                        SYNTH_L_EXPECTED_POINTS,
                        HEAP_SPEC,
                        forkIdx,
                        2,
                        5,
                        false
                ));
            }
        }

        // 3. 独立 JFR Profile 诊断单元（同批 64：A64 vs D64，隔离计时）
        order++;
        plans.add(new ForkUnitPlan(
                "unit-p0-diag-synthl-a-b64",
                order,
                "DIAG_JFR_STAGE",
                "DIAG_A64",
                QdrantSerializationBenchSupport.SerializationMode.LEGACY_STRING,
                64,
                "SYNTH_L_10002",
                BenchmarkCorpusManager.CORPUS_SYNTHETIC_L,
                SYNTH_L_EXPECTED_POINTS,
                HEAP_SPEC,
                1,
                2,
                3,
                true
        ));
        order++;
        plans.add(new ForkUnitPlan(
                "unit-p0-diag-synthl-d-b64",
                order,
                "DIAG_JFR_STAGE",
                "DIAG_D64",
                QdrantSerializationBenchSupport.SerializationMode.STREAMING,
                64,
                "SYNTH_L_10002",
                BenchmarkCorpusManager.CORPUS_SYNTHETIC_L,
                SYNTH_L_EXPECTED_POINTS,
                HEAP_SPEC,
                1,
                2,
                3,
                true
        ));

        // 4. 大负载端到端对照（Synthetic-L 10,002 切片全链路 RepoIndexPipelineService，A64 vs D64 交错 3 fork × 5 正式）
        List<List<String>> e2eRounds = List.of(
                List.of("E2E_A64", "E2E_D64"),
                List.of("E2E_D64", "E2E_A64"),
                List.of("E2E_A64", "E2E_D64")
        );
        for (int round = 0; round < e2eRounds.size(); round++) {
            int forkIdx = round + 1;
            for (String tag : e2eRounds.get(round)) {
                boolean isLegacy = "E2E_A64".equals(tag);
                order++;
                plans.add(new ForkUnitPlan(
                        "unit-p0-e2e-synthl-" + (isLegacy ? "a64" : "d64") + "-f" + forkIdx,
                        order,
                        "E2E_PIPELINE",
                        tag,
                        isLegacy
                                ? QdrantSerializationBenchSupport.SerializationMode.LEGACY_STRING
                                : QdrantSerializationBenchSupport.SerializationMode.STREAMING,
                        64,
                        "SYNTH_L_10002",
                        BenchmarkCorpusManager.CORPUS_SYNTHETIC_L,
                        SYNTH_L_EXPECTED_POINTS,
                        HEAP_SPEC,
                        forkIdx,
                        1,
                        5,
                        false
                ));
            }
        }

        return plans;
    }

    /**
     * 返回 A-F 六组受控规格定义。
     *
     * @return 有序分组表
     */
    public static Map<String, GroupSpec> standardGroupMap() {
        Map<String, GroupSpec> map = new LinkedHashMap<>();
        map.put("A", new GroupSpec("A", QdrantSerializationBenchSupport.SerializationMode.LEGACY_STRING, 64, "旧 String 路径 / 批大小 64（生产基线）"));
        map.put("B", new GroupSpec("B", QdrantSerializationBenchSupport.SerializationMode.LEGACY_STRING, 32, "旧 String 路径 / 批大小 32"));
        map.put("C", new GroupSpec("C", QdrantSerializationBenchSupport.SerializationMode.LEGACY_STRING, 16, "旧 String 路径 / 批大小 16"));
        map.put("D", new GroupSpec("D", QdrantSerializationBenchSupport.SerializationMode.STREAMING, 64, "新流式 RequestBody / 批大小 64"));
        map.put("E", new GroupSpec("E", QdrantSerializationBenchSupport.SerializationMode.STREAMING, 32, "新流式 RequestBody / 批大小 32"));
        map.put("F", new GroupSpec("F", QdrantSerializationBenchSupport.SerializationMode.STREAMING, 16, "新流式 RequestBody / 批大小 16"));
        return map;
    }

    /**
     * 执行 P0 专项基准套件（含独立等价校验、断点续跑与产物汇总）。
     *
     * @param projectRoot   项目根目录
     * @param force         是否强制重跑已完成单元
     * @param summarizeOnly 是否仅基于现存落盘结果重新汇总
     * @param onlyUnits     可选限定运行的单元 ID 集合
     * @throws Exception 执行异常
     */
    public static void runSuite(Path projectRoot,
                                boolean force,
                                boolean summarizeOnly,
                                Set<String> onlyUnits) throws Exception {
        Path outRoot = projectRoot.resolve(OUTPUT_DIR_RELATIVE).normalize();
        Path runsDir = outRoot.resolve("runs");
        Path logsDir = outRoot.resolve("gc-logs");
        Path jfrDir = outRoot.resolve("jfr");
        Path manifestFile = outRoot.resolve("manifest.json");
        Path eqFile = outRoot.resolve("equivalence-check.json");
        Files.createDirectories(runsDir);
        Files.createDirectories(logsDir);
        Files.createDirectories(jfrDir);

        BenchmarkCorpusManager corpusManager = new BenchmarkCorpusManager(projectRoot);
        if (!summarizeOnly) {
            // 1. 复用或只读准备 MyBatis-3 与 Synthetic-L 语料
            Path mybatisDir = corpusManager.ensureCorpusPrepared(BenchmarkCorpusManager.CORPUS_MYBATIS_NEW);
            Path synthLDir = corpusManager.ensureCorpusPrepared(BenchmarkCorpusManager.CORPUS_SYNTHETIC_L);

            // 2. 独立于计时执行逐点等价性与请求数核验（仅在缺失或 force 时重跑）
            if (force || !Files.isRegularFile(eqFile)) {
                runEquivalenceVerification(mybatisDir, synthLDir, eqFile);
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
                    System.out.printf("[P0 %d/%d] SKIP (resume): %s (%s)%n",
                            i + 1, plans.size(), plan.unitId(), statusMap.get(plan.unitId()));
                    continue;
                }

                System.out.printf("[P0 %d/%d] RUN: %s | kind=%s | group=%s | mode=%s | batch=%d | workload=%s | f=%d%n",
                        i + 1, plans.size(), plan.unitId(), plan.unitKind(), plan.groupId(),
                        plan.mode(), plan.batchSize(), plan.workloadId(), plan.forkIndex());
                QdrantSerializationChildWorkerMain.UnitResult result = executeForkUnit(
                        projectRoot, javaBin, classpath, plan, unitJson, logsDir, jfrDir);
                MAPPER.writeValue(unitJson.toFile(), result);

                statusMap.put(plan.unitId(), result.status());
                fileMap.put(plan.unitId(), projectRoot.relativize(unitJson).toString().replace('\\', '/'));
                saveManifest(manifestFile, statusMap, fileMap);

                System.out.printf("         DONE: %s -> status=%s, exitCode=%d, iters=%d%n",
                        plan.unitId(), result.status(), result.exitCode(), result.iterations().size());
            }
        }

        List<QdrantSerializationChildWorkerMain.UnitResult> allUnits =
                refreshAnalysisFromLogs(projectRoot, loadAllUnitResults(runsDir));
        List<QdrantSerializationBenchSupport.EquivalenceReport> eqReports = Files.isRegularFile(eqFile)
                ? MAPPER.readValue(eqFile.toFile(),
                        MAPPER.getTypeFactory().constructCollectionType(List.class,
                                QdrantSerializationBenchSupport.EquivalenceReport.class))
                : List.of();
        writeAggregatedArtifacts(outRoot, plans, allUnits, eqReports);
    }

    private static void runEquivalenceVerification(Path mybatisDir, Path synthLDir, Path eqFile) throws IOException {
        System.out.println("[P0 Equivalence] Preparing MyBatis-3 (3,064) and Synthetic-L (10,002) for point-by-point verification...");
        ObjectMapper mapper = new ObjectMapper();
        List<QdrantSerializationBenchSupport.EquivalenceReport> reports = new ArrayList<>();

        List<CodeVectorPoint> mybatisPoints = QdrantSerializationBenchSupport.prepareVectorPoints(
                mybatisDir, 2000, 100L, "benchmark/" + BenchmarkCorpusManager.CORPUS_MYBATIS_NEW, "bd58d4b1");
        if (mybatisPoints.size() != MYBATIS_EXPECTED_POINTS) {
            throw new IllegalStateException("MyBatis-3 切片数异常: expected=" + MYBATIS_EXPECTED_POINTS
                    + ", actual=" + mybatisPoints.size());
        }
        for (int batchSize : List.of(64, 32, 16)) {
            QdrantSerializationBenchSupport.EquivalenceReport rep =
                    QdrantSerializationBenchSupport.verifyPointByPointEquivalence("MYBATIS_3064", mapper, mybatisPoints, batchSize);
            reports.add(rep);
            System.out.printf("[P0 Equivalence] OK: MYBATIS_3064 batch=%d | pts=%d | reqs=%d | floats=%d | byteExact=%d/%d%n",
                    batchSize, rep.verifiedPoints(), rep.streamingRequests(),
                    rep.verifiedFloatRawBits(), rep.byteExactBatches(), rep.totalBatches());
        }

        List<CodeVectorPoint> synthPoints = QdrantSerializationBenchSupport.prepareVectorPoints(
                synthLDir, 50_000, 100L, "benchmark/" + BenchmarkCorpusManager.CORPUS_SYNTHETIC_L, "bd58d4b1");
        if (synthPoints.size() != SYNTH_L_EXPECTED_POINTS) {
            throw new IllegalStateException("Synthetic-L 切片数异常: expected=" + SYNTH_L_EXPECTED_POINTS
                    + ", actual=" + synthPoints.size());
        }
        for (int batchSize : List.of(64, 32, 16)) {
            QdrantSerializationBenchSupport.EquivalenceReport rep =
                    QdrantSerializationBenchSupport.verifyPointByPointEquivalence("SYNTH_L_10002", mapper, synthPoints, batchSize);
            reports.add(rep);
            System.out.printf("[P0 Equivalence] OK: SYNTH_L_10002 batch=%d | pts=%d | reqs=%d | floats=%d | byteExact=%d/%d%n",
                    batchSize, rep.verifiedPoints(), rep.streamingRequests(),
                    rep.verifiedFloatRawBits(), rep.byteExactBatches(), rep.totalBatches());
        }

        MAPPER.writeValue(eqFile.toFile(), reports);
    }

    private static QdrantSerializationChildWorkerMain.UnitResult executeForkUnit(
            Path projectRoot,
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
        cmd.add(QdrantSerializationChildWorkerMain.class.getName());
        cmd.add(projectRoot.toAbsolutePath().toString());
        cmd.add(plan.unitId());
        cmd.add(Integer.toString(plan.executionOrder()));
        cmd.add(plan.unitKind());
        cmd.add(plan.groupId());
        cmd.add(plan.mode().name());
        cmd.add(Integer.toString(plan.batchSize()));
        cmd.add(plan.workloadId());
        cmd.add(plan.corpusId());
        cmd.add(Integer.toString(plan.expectedPoints()));
        cmd.add(plan.heapSpec());
        cmd.add(Integer.toString(plan.forkIndex()));
        cmd.add(Integer.toString(plan.warmupIters()));
        cmd.add(Integer.toString(plan.measureIters()));
        cmd.add(Boolean.toString(plan.diagnosticMode()));
        cmd.add(unitJson.toAbsolutePath().toString());

        String startedAt = Instant.now().toString();
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(projectRoot.toFile());
        pb.redirectError(stderrLog.toFile());
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);

        Process proc = pb.start();
        boolean finished = proc.waitFor(10, TimeUnit.MINUTES);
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

        QdrantSerializationChildWorkerMain.UnitResult child = Files.isRegularFile(unitJson)
                ? MAPPER.readValue(unitJson.toFile(), QdrantSerializationChildWorkerMain.UnitResult.class) : null;

        List<QdrantSerializationChildWorkerMain.IterationMetric> iterations =
                child != null ? child.iterations() : List.of();
        String status = child != null ? child.status() : (exitCode == 0 ? "OK" : "FAILED");
        String errorMsg = child != null ? child.errorMessage() : "";
        if (exitCode != 0 && "OK".equals(status)) {
            status = stderrText.contains("OutOfMemoryError") ? "OOM" : "FAILED";
            errorMsg = extractFirstErrorLine(stderrText, "子 JVM 异常退出 code=" + exitCode);
        } else if (child == null) {
            status = stderrText.contains("OutOfMemoryError") ? "OOM" : "FAILED";
            errorMsg = extractFirstErrorLine(stderrText, "子 JVM 未产出结果文件 code=" + exitCode);
        }

        String scenarioId = plan.workloadId() + "_" + plan.groupId();
        BenchmarkModels.GcSummary gcSummary = parseMeasureGcSummary(gcLog, iterations);
        QdrantSerializationBenchSupport.HumongousRegionStats humStats = parseMeasureHumongousStats(gcLog, iterations);
        BenchmarkModels.JfrHotspotSummary jfrSummary = null;
        QdrantSerializationBenchSupport.JfrCategoryDiagnosis jfrCat = null;
        if (plan.diagnosticMode() && jfrFile != null && Files.isRegularFile(jfrFile)) {
            jfrSummary = GcAndJfrAnalyzer.analyzeJfr(jfrFile, scenarioId, 12);
            jfrCat = QdrantSerializationBenchSupport.analyzeJfrCategories(jfrFile, scenarioId);
        }

        return new QdrantSerializationChildWorkerMain.UnitResult(
                plan.unitId(),
                plan.executionOrder(),
                plan.unitKind(),
                scenarioId,
                plan.groupId(),
                plan.mode().name(),
                plan.batchSize(),
                plan.workloadId(),
                plan.corpusId(),
                child != null ? child.actualPointCount() : 0,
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
                gcSummary,
                humStats,
                jfrSummary,
                jfrCat,
                child != null ? child.startedAtIso() : startedAt,
                child != null ? child.finishedAtIso() : finishedAt
        );
    }

    private static BenchmarkModels.GcSummary parseMeasureGcSummary(
            Path gcLog, List<QdrantSerializationChildWorkerMain.IterationMetric> iterations) {
        List<QdrantSerializationChildWorkerMain.IterationMetric> measure = iterations.stream()
                .filter(it -> "MEASURE".equals(it.phase())).toList();
        if (measure.isEmpty()) {
            return null;
        }
        double winStart = measure.stream().mapToDouble(QdrantSerializationChildWorkerMain.IterationMetric::uptimeStartSec).min().orElse(0.0d);
        double winEnd = measure.stream().mapToDouble(QdrantSerializationChildWorkerMain.IterationMetric::uptimeEndSec).max().orElse(0.0d);
        return GcAndJfrAnalyzer.parseGcLog(gcLog, winStart, winEnd);
    }

    private static QdrantSerializationBenchSupport.HumongousRegionStats parseMeasureHumongousStats(
            Path gcLog, List<QdrantSerializationChildWorkerMain.IterationMetric> iterations) {
        List<QdrantSerializationChildWorkerMain.IterationMetric> measure = iterations.stream()
                .filter(it -> "MEASURE".equals(it.phase())).toList();
        if (measure.isEmpty()) {
            return new QdrantSerializationBenchSupport.HumongousRegionStats(0, 0, 0);
        }
        double winStart = measure.stream().mapToDouble(QdrantSerializationChildWorkerMain.IterationMetric::uptimeStartSec).min().orElse(0.0d);
        double winEnd = measure.stream().mapToDouble(QdrantSerializationChildWorkerMain.IterationMetric::uptimeEndSec).max().orElse(0.0d);
        return QdrantSerializationBenchSupport.parseHumongousRegionStats(gcLog, winStart, winEnd);
    }

    private static void writeAggregatedArtifacts(Path outRoot,
                                                 List<ForkUnitPlan> plans,
                                                 List<QdrantSerializationChildWorkerMain.UnitResult> units,
                                                 List<QdrantSerializationBenchSupport.EquivalenceReport> eqReports) throws IOException {
        // 1. 原始逐轮 CSV（含执行次序、分组、预热/正式窗口、全部 JVM 与请求指标）
        Path csvFile = outRoot.resolve("raw-iterations.csv");
        StringBuilder csv = new StringBuilder();
        csv.append("unitId,executionOrder,unitKind,diagnosticMode,scenarioId,workloadId,groupId,mode,batchSize,")
                .append("heapSpec,forkIndex,iteration,phase,status,elapsedMs,pointCount,throughputPointsPerSec,")
                .append("throughputMiBPerSec,requestCount,totalBytes,maxBatchBytes,minBatchBytes,")
                .append("threadAllocatedBytes,sampledHeapPeakBytes,heapUsedBeforeBytes,heapUsedAfterBytes,oldGenUsedAfterBytes,")
                .append("gcCountDelta,gcTimeMsDelta,gcMaxPauseMs,lastPostGcHeapBytes,lastPostGcOldGenBytes,")
                .append("uptimeStartSec,uptimeEndSec,errorMessage\n");

        Map<String, List<QdrantSerializationChildWorkerMain.IterationMetric>> measureByScenario = new LinkedHashMap<>();
        Map<String, List<BenchmarkModels.GcSummary>> gcByScenario = new LinkedHashMap<>();
        Map<String, List<QdrantSerializationBenchSupport.HumongousRegionStats>> humByScenario = new LinkedHashMap<>();
        Map<String, QdrantSerializationChildWorkerMain.UnitResult> diagUnits = new LinkedHashMap<>();

        // 按固定展示顺序预初始化场景键
        for (String workload : List.of("MYBATIS_3064", "SYNTH_L_10002")) {
            for (String g : List.of("A", "B", "C", "D", "E", "F")) {
                String sid = workload + "_" + g;
                measureByScenario.put(sid, new ArrayList<>());
                gcByScenario.put(sid, new ArrayList<>());
                humByScenario.put(sid, new ArrayList<>());
            }
        }
        for (String e2e : List.of("SYNTH_L_10002_E2E_A64", "SYNTH_L_10002_E2E_D64")) {
            measureByScenario.put(e2e, new ArrayList<>());
            gcByScenario.put(e2e, new ArrayList<>());
            humByScenario.put(e2e, new ArrayList<>());
        }

        List<QdrantSerializationChildWorkerMain.UnitResult> sortedUnits = units.stream()
                .sorted(java.util.Comparator.comparingInt(QdrantSerializationChildWorkerMain.UnitResult::executionOrder))
                .toList();

        for (QdrantSerializationChildWorkerMain.UnitResult u : sortedUnits) {
            if (u.diagnosticMode()) {
                diagUnits.put(u.scenarioId(), u);
            }
            for (QdrantSerializationChildWorkerMain.IterationMetric r : u.iterations()) {
                csv.append(csvEscape(u.unitId())).append(',')
                        .append(u.executionOrder()).append(',')
                        .append(csvEscape(r.unitKind())).append(',')
                        .append(u.diagnosticMode()).append(',')
                        .append(csvEscape(r.scenarioId())).append(',')
                        .append(csvEscape(r.workloadId())).append(',')
                        .append(csvEscape(r.groupId())).append(',')
                        .append(csvEscape(r.mode())).append(',')
                        .append(r.batchSize()).append(',')
                        .append(csvEscape(r.heapSpec())).append(',')
                        .append(r.forkIndex()).append(',')
                        .append(r.iteration()).append(',')
                        .append(csvEscape(r.phase())).append(',')
                        .append(csvEscape(r.status())).append(',')
                        .append(r.elapsedMs()).append(',')
                        .append(r.pointCount()).append(',')
                        .append(r.throughputPointsPerSec()).append(',')
                        .append(r.throughputMiBPerSec()).append(',')
                        .append(r.requestCount()).append(',')
                        .append(r.totalBytes()).append(',')
                        .append(r.maxBatchBytes()).append(',')
                        .append(r.minBatchBytes()).append(',')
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

                if (!u.diagnosticMode() && "MEASURE".equals(r.phase())) {
                    measureByScenario.computeIfAbsent(r.scenarioId(), k -> new ArrayList<>()).add(r);
                }
            }
            if (!u.diagnosticMode() && u.gcSummary() != null) {
                gcByScenario.computeIfAbsent(u.scenarioId(), k -> new ArrayList<>()).add(u.gcSummary());
            }
            if (!u.diagnosticMode() && u.humongousRegionStats() != null) {
                humByScenario.computeIfAbsent(u.scenarioId(), k -> new ArrayList<>()).add(u.humongousRegionStats());
            }
        }
        Files.writeString(csvFile, csv.toString(), StandardCharsets.UTF_8);

        // 2. 场景聚合统计
        List<ScenarioSummary> summaries = new ArrayList<>();
        for (Map.Entry<String, List<QdrantSerializationChildWorkerMain.IterationMetric>> e : measureByScenario.entrySet()) {
            String scenarioId = e.getKey();
            List<QdrantSerializationChildWorkerMain.IterationMetric> all = e.getValue();
            if (all.isEmpty()) {
                continue;
            }
            List<QdrantSerializationChildWorkerMain.IterationMetric> ok = all.stream()
                    .filter(r -> "OK".equals(r.status())).toList();
            QdrantSerializationChildWorkerMain.IterationMetric sample = all.get(0);

            List<Double> elapsed = ok.stream().map(QdrantSerializationChildWorkerMain.IterationMetric::elapsedMs).toList();
            List<Double> tpPts = ok.stream().map(QdrantSerializationChildWorkerMain.IterationMetric::throughputPointsPerSec).toList();
            List<Double> tpMiB = ok.stream().map(QdrantSerializationChildWorkerMain.IterationMetric::throughputMiBPerSec).toList();
            List<Double> allocMiB = ok.stream().map(r -> r.threadAllocatedBytes() / (1024.0d * 1024.0d)).toList();
            List<Double> allocRate = ok.stream()
                    .map(r -> r.elapsedMs() > 0.0d ? (r.threadAllocatedBytes() / (1024.0d * 1024.0d)) / (r.elapsedMs() / 1000.0d) : 0.0d)
                    .toList();
            List<Double> peakMiB = ok.stream().map(r -> r.sampledHeapPeakBytes() / (1024.0d * 1024.0d)).toList();
            List<Double> postHeapMiB = ok.stream().filter(r -> r.lastPostGcHeapBytes() > 0L)
                    .map(r -> r.lastPostGcHeapBytes() / (1024.0d * 1024.0d)).toList();
            List<Double> postOldMiB = ok.stream().filter(r -> r.lastPostGcOldGenBytes() >= 0L)
                    .map(r -> r.lastPostGcOldGenBytes() / (1024.0d * 1024.0d)).toList();

            List<BenchmarkModels.GcSummary> gcList = gcByScenario.getOrDefault(scenarioId, List.of());
            List<QdrantSerializationBenchSupport.HumongousRegionStats> humList =
                    humByScenario.getOrDefault(scenarioId, List.of());
            int youngGc = gcList.stream().mapToInt(BenchmarkModels.GcSummary::youngGcCount).sum();
            int mixedGc = gcList.stream().mapToInt(BenchmarkModels.GcSummary::mixedGcCount).sum();
            int fullGc = gcList.stream().mapToInt(BenchmarkModels.GcSummary::fullGcCount).sum();
            int remarkCleanup = gcList.stream().mapToInt(BenchmarkModels.GcSummary::remarkCleanupPauseCount).sum();
            int totalPauseCount = gcList.stream().mapToInt(BenchmarkModels.GcSummary::totalGcCount).sum();
            int humongousIds = gcList.stream().mapToInt(BenchmarkModels.GcSummary::humongousTriggerGcIds).sum();
            int evacFailIds = gcList.stream().mapToInt(BenchmarkModels.GcSummary::evacuationFailureGcIds).sum();
            int maxPreHumRegions = humList.stream()
                    .mapToInt(QdrantSerializationBenchSupport.HumongousRegionStats::maxPreGcHumongousRegions).max().orElse(0);
            int totalReclaimedHumRegions = humList.stream()
                    .mapToInt(QdrantSerializationBenchSupport.HumongousRegionStats::totalReclaimedHumongousRegions).sum();
            double totalPauseMs = gcList.stream().mapToDouble(BenchmarkModels.GcSummary::totalGcPauseMs).sum();
            double maxPauseMs = gcList.stream().mapToDouble(BenchmarkModels.GcSummary::maxGcPauseMs).max().orElse(0.0d);
            int safepointCount = gcList.stream().mapToInt(BenchmarkModels.GcSummary::safepointCount).sum();
            double safepointTotalMs = gcList.stream().mapToDouble(BenchmarkModels.GcSummary::safepointTotalMs).sum();

            int reqCount = ok.isEmpty() ? 0 : ok.get(0).requestCount();
            long totalBytes = ok.isEmpty() ? 0L : ok.get(0).totalBytes();
            long maxBatchBytes = ok.isEmpty() ? 0L : ok.get(0).maxBatchBytes();
            double meanBatchKiB = reqCount > 0 ? (totalBytes / 1024.0d) / reqCount : 0.0d;

            summaries.add(new ScenarioSummary(
                    scenarioId,
                    sample.unitKind(),
                    sample.workloadId(),
                    sample.groupId(),
                    sample.mode(),
                    sample.batchSize(),
                    sample.pointCount(),
                    gcList.size(),
                    ok.size(),
                    all.size(),
                    (int) all.stream().filter(r -> "OOM".equals(r.status())).count(),
                    round2(GcAndJfrAnalyzer.median(elapsed)),
                    round2(GcAndJfrAnalyzer.iqr(elapsed)),
                    round2(elapsed.isEmpty() ? 0.0d : Collections.min(elapsed)),
                    round2(elapsed.isEmpty() ? 0.0d : Collections.max(elapsed)),
                    round1(GcAndJfrAnalyzer.median(tpPts)),
                    round2(GcAndJfrAnalyzer.median(tpMiB)),
                    round2(GcAndJfrAnalyzer.median(allocMiB)),
                    round2(GcAndJfrAnalyzer.iqr(allocMiB)),
                    round1(GcAndJfrAnalyzer.median(allocRate)),
                    round1(GcAndJfrAnalyzer.median(peakMiB)),
                    round1(peakMiB.isEmpty() ? 0.0d : Collections.max(peakMiB)),
                    postHeapMiB.isEmpty() ? -1.0d : round1(GcAndJfrAnalyzer.median(postHeapMiB)),
                    postOldMiB.isEmpty() ? -1.0d : round1(GcAndJfrAnalyzer.median(postOldMiB)),
                    postHeapMiB.size(),
                    reqCount,
                    round2(totalBytes / (1024.0d * 1024.0d)),
                    round1(meanBatchKiB),
                    maxBatchBytes > 0L ? round1(maxBatchBytes / 1024.0d) : -1.0d,
                    youngGc,
                    mixedGc,
                    fullGc,
                    remarkCleanup,
                    totalPauseCount,
                    humongousIds,
                    evacFailIds,
                    maxPreHumRegions,
                    totalReclaimedHumRegions,
                    round2(totalPauseMs),
                    round2(maxPauseMs),
                    safepointCount,
                    round2(safepointTotalMs)
            ));
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("generatedAtIso", Instant.now().toString());
        payload.put("javaVersion", System.getProperty("java.version"));
        payload.put("osName", System.getProperty("os.name"));
        payload.put("availableProcessors", Runtime.getRuntime().availableProcessors());
        payload.put("executionPlanOrder", plans.stream()
                .map(p -> p.executionOrder() + ":" + p.unitId()).toList());
        payload.put("equivalenceReports", eqReports);
        payload.put("summaries", summaries);
        payload.put("diagnosticUnits", diagUnits);

        MAPPER.writeValue(outRoot.resolve("summary.json").toFile(), payload);
        Files.writeString(outRoot.resolve("summary-report.md"),
                renderMarkdown(summaries, eqReports, diagUnits, sortedUnits),
                StandardCharsets.UTF_8);
    }

    private static String renderMarkdown(List<ScenarioSummary> summaries,
                                         List<QdrantSerializationBenchSupport.EquivalenceReport> eqReports,
                                         Map<String, QdrantSerializationChildWorkerMain.UnitResult> diagUnits,
                                         List<QdrantSerializationChildWorkerMain.UnitResult> sortedUnits) {
        StringBuilder md = new StringBuilder();
        md.append("# CodePulse 2C P0 Qdrant 序列化对照实测汇总（自动生成）\n\n");
        md.append("- 生成时间：").append(Instant.now()).append("\n");
        md.append("- JDK：").append(System.getProperty("java.version"))
                .append(" | OS：").append(System.getProperty("os.name"))
                .append(" | 逻辑 CPU：").append(Runtime.getRuntime().availableProcessors()).append("\n");
        md.append("- 产物目录：`").append(OUTPUT_DIR_RELATIVE).append("/`\n\n");

        md.append("## 1. 独立逐点/逐批等价性核验（计时外执行）\n\n");
        md.append("| 负载 | 批大小 | 点位数 | 向量维度 | 旧/新请求数 | 逐点核验数 | 浮点 raw bits 核验数 | 逐字节一致批数 | 旧/新写出总字节 |\n");
        md.append("| :--- | ---: | ---: | ---: | :--- | ---: | ---: | :--- | :--- |\n");
        for (QdrantSerializationBenchSupport.EquivalenceReport eq : eqReports) {
            md.append(String.format(Locale.ROOT,
                    "| %s | %d | %d | %d | %d / %d | %d | %d | %d/%d | %d / %d |\n",
                    eq.workloadId(), eq.batchSize(), eq.pointCount(), eq.vectorDim(),
                    eq.legacyRequests(), eq.streamingRequests(), eq.verifiedPoints(),
                    eq.verifiedFloatRawBits(), eq.byteExactBatches(), eq.totalBatches(),
                    eq.legacyTotalBytes(), eq.streamingTotalBytes()));
        }

        md.append("\n## 2. A-F 序列化子阶段对照汇总（G1 JDK 21 `-Xms512m -Xmx512m`，3 独立 fork × 5 正式迭代）\n\n");
        appendSummaryTables(md, summaries.stream().filter(s -> "STAGE_SERIALIZATION".equals(s.unitKind())).toList());

        md.append("\n## 3. 大负载端到端索引管道对照（Synthetic-L 10,002 切片，`RepoIndexPipelineService`）\n\n");
        appendSummaryTables(md, summaries.stream().filter(s -> "E2E_PIPELINE".equals(s.unitKind())).toList());

        md.append("\n## 4. A64 vs D64 独立 JFR Profile 诊断（仅正式测量窗）\n\n");
        for (QdrantSerializationChildWorkerMain.UnitResult u : diagUnits.values()) {
            md.append("### ").append(u.scenarioId()).append(" (`").append(u.unitId()).append("`)\n");
            if (u.gcSummary() != null) {
                BenchmarkModels.GcSummary g = u.gcSummary();
                md.append(String.format(Locale.ROOT,
                        "- 正式窗 GC：Young=%d, Mixed=%d, Full=%d, Remark/Cleanup=%d, TotalPause=%d, Humongous(ID)=%d, EvacFail(ID)=%d, PauseSum=%.2f ms, MaxPause=%.2f ms\n",
                        g.youngGcCount(), g.mixedGcCount(), g.fullGcCount(), g.remarkCleanupPauseCount(),
                        g.totalGcCount(), g.humongousTriggerGcIds(), g.evacuationFailureGcIds(),
                        g.totalGcPauseMs(), g.maxGcPauseMs()));
            }
            if (u.humongousRegionStats() != null) {
                QdrantSerializationBenchSupport.HumongousRegionStats hs = u.humongousRegionStats();
                md.append(String.format(Locale.ROOT,
                        "- 正式窗 G1 Humongous Region 峰值：%d（累计提前回收 %d）\n",
                        hs.maxPreGcHumongousRegions(), hs.totalReclaimedHumongousRegions()));
            }
            if (u.jfrCategoryDiagnosis() != null) {
                QdrantSerializationBenchSupport.JfrCategoryDiagnosis cat = u.jfrCategoryDiagnosis();
                md.append(String.format(Locale.ROOT,
                        "- JFR 正式窗（%d 窗）：分配采样 %d（采样权重估算 %.1f MiB），CPU 采样 %d\n\n",
                        cat.measureWindowCount(), cat.totalAllocSamples(),
                        cat.totalAllocWeightBytes() / (1024.0d * 1024.0d),
                        cat.totalCpuSamples()));

                md.append("**分配采样权重分类（前 20 帧单桶归因）**\n\n");
                cat.allocWeightBytesByCategory().entrySet().stream()
                        .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                        .forEach(entry -> {
                            double pct = cat.totalAllocWeightBytes() > 0
                                    ? (entry.getValue() * 100.0d) / cat.totalAllocWeightBytes() : 0.0d;
                            long cnt = cat.allocSamplesByCategory().getOrDefault(entry.getKey(), 0L);
                            md.append(String.format(Locale.ROOT, "- `%.1f%%` (%.1f MiB, %d samples) %s\n",
                                    pct, entry.getValue() / (1024.0d * 1024.0d), cnt, entry.getKey()));
                        });
                md.append("\n**CPU 采样分类（前 20 帧单桶归因）**\n\n");
                cat.cpuSamplesByCategory().entrySet().stream()
                        .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                        .forEach(entry -> {
                            double pct = cat.totalCpuSamples() > 0
                                    ? (entry.getValue() * 100.0d) / cat.totalCpuSamples() : 0.0d;
                            md.append(String.format(Locale.ROOT, "- `%.1f%%` (%d samples) %s\n",
                                    pct, entry.getValue(), entry.getKey()));
                        });
            }
            if (u.jfrSummary() != null) {
                md.append("\n**Top 分配对象类型**\n\n");
                for (BenchmarkModels.StackHotspot h : u.jfrSummary().topAllocClasses().stream().limit(6).toList()) {
                    md.append(String.format(Locale.ROOT, "- `%.1f%%` (%.1f MiB, %d samples) `%s`\n",
                            h.ratio() * 100.0d, h.weight() / (1024.0d * 1024.0d), h.count(), h.label()));
                }
            }
            md.append("\n");
        }

        md.append("## 5. 打散执行顺序审计\n\n");
        for (QdrantSerializationChildWorkerMain.UnitResult u : sortedUnits) {
            md.append(String.format(Locale.ROOT, "- `#%02d` `%s` (%s / %s / batch=%d / fork=%d / status=%s)\n",
                    u.executionOrder(), u.unitId(), u.workloadId(), u.groupId(),
                    u.batchSize(), u.forkIndex(), u.status()));
        }
        return md.toString();
    }

    private static void appendSummaryTables(StringBuilder md, List<ScenarioSummary> rows) {
        md.append("### 性能、分配与请求体积\n\n");
        md.append("| 场景 ID | 路径 / 批大小 | 样本(OK/总/OOM) | 中位耗时 ms (IQR) | 耗时范围 ms | 吞吐 (点/s) | 吞吐 (MiB/s) | 线程分配 MiB (IQR) | 分配速率 MiB/s | 采样堆峰 MiB (中位/最大) | 请求数 | 总写出 MiB | 均值/最大单批 KiB |\n");
        md.append("| :--- | :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n");
        for (ScenarioSummary s : rows) {
            String batchKiBCell = s.maxBatchKiB() < 0.0d
                    ? String.format(Locale.ROOT, "%.1f / N/A", s.meanBatchKiB())
                    : String.format(Locale.ROOT, "%.1f / %.1f", s.meanBatchKiB(), s.maxBatchKiB());
            md.append(String.format(Locale.ROOT,
                    "| %s | %s / %d | %d/%d/%d | %.2f (%.2f) | %.2f-%.2f | %.1f | %.2f | %.2f (%.2f) | %.1f | %.1f / %.1f | %d | %.2f | %s |\n",
                    s.scenarioId(), s.mode(), s.batchSize(), s.okSamples(), s.totalSamples(), s.oomSamples(),
                    s.medianElapsedMs(), s.iqrElapsedMs(), s.minElapsedMs(), s.maxElapsedMs(),
                    s.medianThroughputPointsPerSec(), s.medianThroughputMiBPerSec(),
                    s.medianAllocMiB(), s.iqrAllocMiB(), s.medianAllocRateMiBPerSec(),
                    s.medianSampledPeakHeapMiB(), s.maxSampledPeakHeapMiB(),
                    s.requestCount(), s.totalWrittenMiB(), batchKiBCell));
        }

        md.append("\n### 正式测量窗 `-Xlog:gc*,safepoint` 精确汇总\n\n");
        md.append("| 场景 ID | Fork | Young GC | Mixed GC | Full GC | Remark/Cleanup | 总Pause | Humongous触发(去重ID) | Humongous区峰/回收 | EvacFail(去重ID) | GC停顿累计 ms | 最大GC停顿 ms | Safepoint次 | Safepoint累计 ms | GC后堆/老年代 MiB (`n_gc`) |\n");
        md.append("| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | :--- |\n");
        for (ScenarioSummary s : rows) {
            String postGc = s.medianPostGcHeapMiB() < 0.0d
                    ? "N/A (`0/" + s.okSamples() + "`)"
                    : String.format(Locale.ROOT, "%.1f / %s (`%d/%d`)",
                    s.medianPostGcHeapMiB(),
                    s.medianPostGcOldGenMiB() < 0.0d ? "N/A" : String.format(Locale.ROOT, "%.1f", s.medianPostGcOldGenMiB()),
                    s.gcSampleRounds(), s.okSamples());
            md.append(String.format(Locale.ROOT,
                    "| %s | %d | %d | %d | %d | %d | %d | %d | %d / %d | %d | %.2f | %.2f | %d | %.2f | %s |\n",
                    s.scenarioId(), s.forks(), s.youngGcCount(), s.mixedGcCount(), s.fullGcCount(),
                    s.remarkCleanupCount(), s.totalPauseCount(), s.humongousGcIds(),
                    s.maxPreGcHumongousRegions(), s.totalReclaimedHumongousRegions(),
                    s.evacFailGcIds(),
                    s.totalGcPauseMs(), s.maxGcPauseMs(), s.safepointCount(), s.safepointTotalMs(), postGc));
        }
    }

    private static List<QdrantSerializationChildWorkerMain.UnitResult> refreshAnalysisFromLogs(
            Path projectRoot, List<QdrantSerializationChildWorkerMain.UnitResult> units) {
        List<QdrantSerializationChildWorkerMain.UnitResult> refreshed = new ArrayList<>(units.size());
        for (QdrantSerializationChildWorkerMain.UnitResult u : units) {
            BenchmarkModels.GcSummary gc = u.gcSummary();
            QdrantSerializationBenchSupport.HumongousRegionStats hum = u.humongousRegionStats();
            if (u.gcLogPath() != null && !u.gcLogPath().isBlank()) {
                Path gcLog = projectRoot.resolve(u.gcLogPath()).normalize();
                if (Files.isRegularFile(gcLog)) {
                    gc = parseMeasureGcSummary(gcLog, u.iterations());
                    hum = parseMeasureHumongousStats(gcLog, u.iterations());
                }
            }
            BenchmarkModels.JfrHotspotSummary jfr = u.jfrSummary();
            QdrantSerializationBenchSupport.JfrCategoryDiagnosis cat = u.jfrCategoryDiagnosis();
            if (u.diagnosticMode() && u.jfrPath() != null && !u.jfrPath().isBlank()) {
                Path jfrFile = projectRoot.resolve(u.jfrPath()).normalize();
                if (Files.isRegularFile(jfrFile)) {
                    jfr = GcAndJfrAnalyzer.analyzeJfr(jfrFile, u.scenarioId(), 12);
                    cat = QdrantSerializationBenchSupport.analyzeJfrCategories(jfrFile, u.scenarioId());
                }
            }
            refreshed.add(new QdrantSerializationChildWorkerMain.UnitResult(
                    u.unitId(), u.executionOrder(), u.unitKind(), u.scenarioId(), u.groupId(),
                    u.mode(), u.batchSize(), u.workloadId(), u.corpusId(), u.actualPointCount(),
                    u.heapSpec(), u.forkIndex(), u.diagnosticMode(), u.jvmArgs(), u.exitCode(),
                    u.status(), u.errorMessage(), u.gcLogPath(), u.jfrPath(), u.iterations(),
                    gc, hum, jfr, cat, u.startedAtIso(), u.finishedAtIso()
            ));
        }
        return refreshed;
    }

    private static List<QdrantSerializationChildWorkerMain.UnitResult> loadAllUnitResults(Path runsDir) throws IOException {
        if (!Files.isDirectory(runsDir)) {
            return List.of();
        }
        List<Path> files;
        try (var stream = Files.list(runsDir)) {
            files = stream.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted()
                    .collect(Collectors.toList());
        }
        List<QdrantSerializationChildWorkerMain.UnitResult> list = new ArrayList<>(files.size());
        for (Path f : files) {
            list.add(MAPPER.readValue(f.toFile(), QdrantSerializationChildWorkerMain.UnitResult.class));
        }
        return list;
    }

    private static BenchmarkModels.ManifestState loadOrCreateManifest(Path manifestFile) throws IOException {
        if (Files.isRegularFile(manifestFile)) {
            return MAPPER.readValue(manifestFile.toFile(), BenchmarkModels.ManifestState.class);
        }
        return new BenchmarkModels.ManifestState("2C-P0-v1", Instant.now().toString(), Map.of(), Map.of());
    }

    private static void saveManifest(Path manifestFile,
                                     Map<String, String> statusMap,
                                     Map<String, String> fileMap) throws IOException {
        MAPPER.writeValue(manifestFile.toFile(),
                new BenchmarkModels.ManifestState("2C-P0-v1", Instant.now().toString(), statusMap, fileMap));
    }

    private static String extractFirstErrorLine(String stderr, String fallback) {
        if (stderr == null || stderr.isBlank()) {
            return fallback;
        }
        for (String line : stderr.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                return trimmed.length() > 300 ? trimmed.substring(0, 300) : trimmed;
            }
        }
        return fallback;
    }

    private static String csvEscape(String v) {
        if (v == null) {
            return "";
        }
        if (v.contains(",") || v.contains("\"") || v.contains("\n") || v.contains("\r")) {
            return "\"" + v.replace("\"", "\"\"") + "\"";
        }
        return v;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static double round1(double v) {
        return Math.round(v * 10.0d) / 10.0d;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0d) / 100.0d;
    }

    /**
     * A-F 受控分组规格。
     */
    public record GroupSpec(
            String groupId,
            QdrantSerializationBenchSupport.SerializationMode mode,
            int batchSize,
            String description
    ) {
    }

    /**
     * 单个独立 JVM fork 执行单元计划。
     */
    public record ForkUnitPlan(
            String unitId,
            int executionOrder,
            String unitKind,
            String groupId,
            QdrantSerializationBenchSupport.SerializationMode mode,
            int batchSize,
            String workloadId,
            String corpusId,
            int expectedPoints,
            String heapSpec,
            int forkIndex,
            int warmupIters,
            int measureIters,
            boolean diagnosticMode
    ) {
    }

    /**
     * 单个受控场景跨 fork 正式窗口汇总统计。
     */
    public record ScenarioSummary(
            String scenarioId,
            String unitKind,
            String workloadId,
            String groupId,
            String mode,
            int batchSize,
            int pointCount,
            int forks,
            int okSamples,
            int totalSamples,
            int oomSamples,
            double medianElapsedMs,
            double iqrElapsedMs,
            double minElapsedMs,
            double maxElapsedMs,
            double medianThroughputPointsPerSec,
            double medianThroughputMiBPerSec,
            double medianAllocMiB,
            double iqrAllocMiB,
            double medianAllocRateMiBPerSec,
            double medianSampledPeakHeapMiB,
            double maxSampledPeakHeapMiB,
            double medianPostGcHeapMiB,
            double medianPostGcOldGenMiB,
            int gcSampleRounds,
            int requestCount,
            double totalWrittenMiB,
            double meanBatchKiB,
            double maxBatchKiB,
            int youngGcCount,
            int mixedGcCount,
            int fullGcCount,
            int remarkCleanupCount,
            int totalPauseCount,
            int humongousGcIds,
            int evacFailGcIds,
            int maxPreGcHumongousRegions,
            int totalReclaimedHumongousRegions,
            double totalGcPauseMs,
            double maxGcPauseMs,
            int safepointCount,
            double safepointTotalMs
    ) {
    }
}

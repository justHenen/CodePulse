package com.codepulse.benchmark.jvm;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.codepulse.service.vector.CodeVectorPoint;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 2C P0 Qdrant 向量写入序列化独立 JDK 21 子 JVM 执行入口。
 * <p>
 * 每个独立 fork 只执行单个受控分组（A-F、独立 JFR 诊断或大负载端到端对照），消除跨组 JIT 与堆状态串扰：
 * <ul>
 *     <li>{@code STAGE_SERIALIZATION} / {@code DIAG_JFR_STAGE}：在测量外准备固定语料与确定性 1024 维非零向量点位，
 *         完成一次预热前清理后执行预热与正式迭代，真实调用旧/新 {@code RequestBody} 生成与有界 Okio 计数 Sink 排空；</li>
 *     <li>{@code E2E_PIPELINE}：调用生产 {@link BenchmarkPipelineHarness} 驱动完整 {@code RepoIndexPipelineService}，
 *         仅在 Qdrant Upsert 端口替换旧 String 64 批与新流式 64 批，用于区分序列化子阶段与整仓索引耗时。</li>
 * </ul>
 */
public final class QdrantSerializationChildWorkerMain {

    private static final AtomicLong BLACKHOLE = new AtomicLong(0L);

    private QdrantSerializationChildWorkerMain() {
    }

    /**
     * 子 JVM 进程主入口。
     * <p>
     * 参数顺序：{@code <projectRoot> <unitId> <executionOrder> <unitKind> <groupId> <mode> <batchSize> <workloadId> <corpusId> <expectedPoints> <heapSpec> <forkIndex> <warmupIters> <measureIters> <diagnosticMode> <unitOutputJson>}
     *
     * @param args 命令行参数
     * @throws Exception 执行或落盘异常
     */
    public static void main(String[] args) throws Exception {
        if (args.length < 16) {
            throw new IllegalArgumentException("P0 子 JVM 参数不足，期望 16 个参数，实际: " + args.length);
        }
        suppressVerboseLogging();

        Path projectRoot = Path.of(args[0]).toAbsolutePath().normalize();
        String unitId = args[1];
        int executionOrder = Integer.parseInt(args[2]);
        String unitKind = args[3];
        String groupId = args[4];
        QdrantSerializationBenchSupport.SerializationMode mode =
                QdrantSerializationBenchSupport.SerializationMode.valueOf(args[5]);
        int batchSize = Integer.parseInt(args[6]);
        String workloadId = args[7];
        String corpusId = args[8];
        int expectedPoints = Integer.parseInt(args[9]);
        String heapSpec = args[10];
        int forkIndex = Integer.parseInt(args[11]);
        int warmupIters = Integer.parseInt(args[12]);
        int measureIters = Integer.parseInt(args[13]);
        boolean diagnosticMode = Boolean.parseBoolean(args[14]);
        Path outputJson = Path.of(args[15]).toAbsolutePath().normalize();

        String startedAt = Instant.now().toString();
        String scenarioId = workloadId + "_" + groupId;

        Map<String, BenchmarkModels.CorpusSpec> corpora = BenchmarkCorpusManager.standardSpecs();
        BenchmarkModels.CorpusSpec corpusSpec = corpora.get(corpusId);
        if (corpusSpec == null) {
            throw new IllegalArgumentException("未知语料 ID: " + corpusId);
        }
        BenchmarkCorpusManager corpusManager = new BenchmarkCorpusManager(projectRoot);
        Path corpusDir = corpusManager.ensureCorpusPrepared(corpusSpec);

        List<IterationMetric> iterations = new ArrayList<>(warmupIters + measureIters);
        String status = "OK";
        String errorMessage = "";
        int actualPointCount = 0;

        try (JvmMetricsCollector collector = new JvmMetricsCollector()) {
            if ("E2E_PIPELINE".equals(unitKind)) {
                BenchmarkPipelineHarness.QdrantUpsertExecutor executor =
                        QdrantSerializationBenchSupport.createPipelineQdrantExecutor(mode, batchSize);
                try (BenchmarkPipelineHarness harness = new BenchmarkPipelineHarness(corpusSpec.maxFilesLimit(), executor)) {
                    int seq = 0;
                    for (int w = 1; w <= warmupIters; w++) {
                        seq++;
                        IterationMetric rec = runE2eIteration(
                                harness, collector, scenarioId, unitKind, groupId, mode.name(), batchSize,
                                workloadId, corpusSpec, corpusDir, heapSpec, forkIndex, executionOrder,
                                w, "WARMUP", seq, expectedPoints);
                        iterations.add(rec);
                        actualPointCount = rec.pointCount();
                        if (!"OK".equals(rec.status())) {
                            status = rec.status();
                            errorMessage = rec.errorMessage();
                            break;
                        }
                    }
                    if ("OK".equals(status)) {
                        for (int m = 1; m <= measureIters; m++) {
                            seq++;
                            IterationMetric rec = runE2eIteration(
                                    harness, collector, scenarioId, unitKind, groupId, mode.name(), batchSize,
                                    workloadId, corpusSpec, corpusDir, heapSpec, forkIndex, executionOrder,
                                    m, "MEASURE", seq, expectedPoints);
                            iterations.add(rec);
                            actualPointCount = rec.pointCount();
                            if (!"OK".equals(rec.status())) {
                                status = rec.status();
                                errorMessage = rec.errorMessage();
                                break;
                            }
                        }
                    }
                }
            } else {
                // 数据准备严格在计时与正式 GC 窗口之外完成
                List<CodeVectorPoint> preparedPoints = QdrantSerializationBenchSupport.prepareVectorPoints(
                        corpusDir,
                        corpusSpec.maxFilesLimit(),
                        100L,
                        "benchmark/" + corpusSpec.corpusId(),
                        corpusSpec.commitSha());
                actualPointCount = preparedPoints.size();
                if (expectedPoints > 0 && actualPointCount != expectedPoints) {
                    throw new IllegalStateException("语料切片数与预期不符: workload=" + workloadId
                            + ", expected=" + expectedPoints + ", actual=" + actualPointCount);
                }

                // 在预热和正式测量开始前清理准备阶段遗留的 AST 临时对象，保证各组起始堆基线一致
                System.gc();

                ObjectMapper sharedMapper = new ObjectMapper();
                for (int w = 1; w <= warmupIters; w++) {
                    IterationMetric rec = runStageIteration(
                            collector, sharedMapper, preparedPoints, scenarioId, unitKind, groupId,
                            mode, batchSize, workloadId, heapSpec, forkIndex, executionOrder, w, "WARMUP");
                    iterations.add(rec);
                    if (!"OK".equals(rec.status())) {
                        status = rec.status();
                        errorMessage = rec.errorMessage();
                        break;
                    }
                }
                if ("OK".equals(status)) {
                    for (int m = 1; m <= measureIters; m++) {
                        IterationMetric rec = runStageIteration(
                                collector, sharedMapper, preparedPoints, scenarioId, unitKind, groupId,
                                mode, batchSize, workloadId, heapSpec, forkIndex, executionOrder, m, "MEASURE");
                        iterations.add(rec);
                        if (!"OK".equals(rec.status())) {
                            status = rec.status();
                            errorMessage = rec.errorMessage();
                            break;
                        }
                    }
                }
            }
        } catch (OutOfMemoryError oom) {
            status = "OOM";
            errorMessage = "OutOfMemoryError: " + (oom.getMessage() == null ? "Java heap space" : oom.getMessage());
        } catch (Throwable ex) {
            status = "FAILED";
            errorMessage = ex.getClass().getSimpleName() + ": " + ex.getMessage();
        }

        String finishedAt = Instant.now().toString();
        UnitResult result = new UnitResult(
                unitId,
                executionOrder,
                unitKind,
                scenarioId,
                groupId,
                mode.name(),
                batchSize,
                workloadId,
                corpusId,
                actualPointCount,
                heapSpec,
                forkIndex,
                diagnosticMode,
                List.of(),
                0,
                status,
                errorMessage,
                "",
                "",
                iterations,
                null,
                null,
                null,
                null,
                startedAt,
                finishedAt
        );

        Files.createDirectories(outputJson.getParent());
        ObjectMapper outMapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        outMapper.writeValue(outputJson.toFile(), result);
    }

    private static IterationMetric runStageIteration(JvmMetricsCollector collector,
                                                     ObjectMapper mapper,
                                                     List<CodeVectorPoint> points,
                                                     String scenarioId,
                                                     String unitKind,
                                                     String groupId,
                                                     QdrantSerializationBenchSupport.SerializationMode mode,
                                                     int batchSize,
                                                     String workloadId,
                                                     String heapSpec,
                                                     int forkIndex,
                                                     int executionOrder,
                                                     int iteration,
                                                     String phase) {
        JvmMetricsCollector.IterationScope scope = collector.beginIteration(
                scenarioId, phase, forkIndex, iteration, 1);

        long allocBefore = collector.currentThreadAllocatedBytes();
        long startNanos = System.nanoTime();
        QdrantSerializationBenchSupport.BatchPassMetrics pass = null;
        String status = "OK";
        String error = "";
        try {
            pass = QdrantSerializationBenchSupport.executeBatchSerializationPass(mode, batchSize, mapper, points);
            BLACKHOLE.addAndGet(pass.checksum());
        } catch (OutOfMemoryError oom) {
            status = "OOM";
            error = "OutOfMemoryError: " + (oom.getMessage() == null ? "Java heap space" : oom.getMessage());
        } catch (Throwable ex) {
            status = "FAILED";
            error = ex.getClass().getSimpleName() + ": " + ex.getMessage();
        }
        double elapsedMs = (System.nanoTime() - startNanos) / 1_000_000.0d;
        long allocAfter = collector.currentThreadAllocatedBytes();
        long allocatedBytes = (allocBefore >= 0L && allocAfter >= allocBefore) ? (allocAfter - allocBefore) : -1L;

        JvmMetricsCollector.IterationJvmSnapshot snap = scope.finish(points.size(), 0L, elapsedMs);
        int reqCount = pass != null ? pass.requestCount() : 0;
        long totalBytes = pass != null ? pass.totalBytes() : 0L;
        long maxBatchBytes = pass != null ? pass.maxBatchBytes() : 0L;
        long minBatchBytes = pass != null ? pass.minBatchBytes() : 0L;
        double throughputPoints = elapsedMs > 0.0d ? (points.size() * 1000.0d) / elapsedMs : 0.0d;
        double throughputMiB = elapsedMs > 0.0d ? ((totalBytes / (1024.0d * 1024.0d)) * 1000.0d) / elapsedMs : 0.0d;

        return new IterationMetric(
                scenarioId,
                unitKind,
                groupId,
                mode.name(),
                batchSize,
                workloadId,
                heapSpec,
                forkIndex,
                executionOrder,
                iteration,
                phase,
                status,
                error,
                round3(elapsedMs),
                points.size(),
                round3(throughputPoints),
                round3(throughputMiB),
                reqCount,
                totalBytes,
                maxBatchBytes,
                minBatchBytes,
                allocatedBytes,
                snap.sampledHeapPeakBytes(),
                snap.heapUsedBeforeBytes(),
                snap.heapUsedAfterBytes(),
                snap.oldGenUsedAfterBytes(),
                snap.gcCountDelta(),
                snap.gcTimeMsDelta(),
                snap.gcMaxPauseMs(),
                snap.lastPostGcHeapBytes(),
                snap.lastPostGcOldGenBytes(),
                round3(snap.uptimeStartSec()),
                round3(snap.uptimeEndSec())
        );
    }

    private static IterationMetric runE2eIteration(BenchmarkPipelineHarness harness,
                                                   JvmMetricsCollector collector,
                                                   String scenarioId,
                                                   String unitKind,
                                                   String groupId,
                                                   String modeName,
                                                   int batchSize,
                                                   String workloadId,
                                                   BenchmarkModels.CorpusSpec corpusSpec,
                                                   Path corpusDir,
                                                   String heapSpec,
                                                   int forkIndex,
                                                   int executionOrder,
                                                   int iteration,
                                                   String phase,
                                                   int seq,
                                                   int expectedPoints) {
        JvmMetricsCollector.IterationScope scope = collector.beginIteration(
                scenarioId, phase, forkIndex, iteration, 1);

        long allocBefore = collector.currentThreadAllocatedBytes();
        long startNanos = System.nanoTime();
        BenchmarkPipelineHarness.TaskRunMetrics taskMetrics = null;
        String status = "OK";
        String error = "";
        try {
            BenchmarkPipelineHarness.TaskRunRequest req = new BenchmarkPipelineHarness.TaskRunRequest(
                    100L,
                    "benchmark/" + corpusSpec.corpusId(),
                    seq,
                    "p0-e2e-" + groupId.toLowerCase() + "-" + seq,
                    corpusDir,
                    corpusSpec.commitSha() + "-e2e",
                    true,
                    BenchmarkPipelineHarness.OldVersionSnapshot.empty(),
                    false,
                    false
            );
            taskMetrics = harness.runSingleIndexTask(req);
            if (expectedPoints > 0 && taskMetrics.chunkCount() != expectedPoints) {
                throw new IllegalStateException("端到端切片数与预期不符: expected=" + expectedPoints
                        + ", actual=" + taskMetrics.chunkCount());
            }
        } catch (OutOfMemoryError oom) {
            status = "OOM";
            error = "OutOfMemoryError: " + (oom.getMessage() == null ? "Java heap space" : oom.getMessage());
        } catch (Throwable ex) {
            status = "FAILED";
            error = ex.getClass().getSimpleName() + ": " + ex.getMessage();
        }
        double elapsedMs = (System.nanoTime() - startNanos) / 1_000_000.0d;
        long allocAfter = collector.currentThreadAllocatedBytes();
        long allocatedBytes = (allocBefore >= 0L && allocAfter >= allocBefore) ? (allocAfter - allocBefore) : -1L;

        int chunks = taskMetrics != null ? taskMetrics.chunkCount() : 0;
        int reqCount = taskMetrics != null ? (int) taskMetrics.qdrantBatches() : 0;
        long totalBytes = taskMetrics != null ? taskMetrics.qdrantSerializedBytes() : 0L;
        JvmMetricsCollector.IterationJvmSnapshot snap = scope.finish(chunks, 0L, elapsedMs);
        double throughputPoints = elapsedMs > 0.0d ? (chunks * 1000.0d) / elapsedMs : 0.0d;
        double throughputMiB = elapsedMs > 0.0d ? ((totalBytes / (1024.0d * 1024.0d)) * 1000.0d) / elapsedMs : 0.0d;

        return new IterationMetric(
                scenarioId,
                unitKind,
                groupId,
                modeName,
                batchSize,
                workloadId,
                heapSpec,
                forkIndex,
                executionOrder,
                iteration,
                phase,
                status,
                error,
                round3(elapsedMs),
                chunks,
                round3(throughputPoints),
                round3(throughputMiB),
                reqCount,
                totalBytes,
                0L,
                0L,
                allocatedBytes,
                snap.sampledHeapPeakBytes(),
                snap.heapUsedBeforeBytes(),
                snap.heapUsedAfterBytes(),
                snap.oldGenUsedAfterBytes(),
                snap.gcCountDelta(),
                snap.gcTimeMsDelta(),
                snap.gcMaxPauseMs(),
                snap.lastPostGcHeapBytes(),
                snap.lastPostGcOldGenBytes(),
                round3(snap.uptimeStartSec()),
                round3(snap.uptimeEndSec())
        );
    }

    private static void suppressVerboseLogging() {
        if (LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) instanceof Logger rootLogger) {
            rootLogger.setLevel(Level.WARN);
        }
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0d) / 1000.0d;
    }

    /**
     * P0 单次迭代原始观测指标记录。
     */
    public record IterationMetric(
            String scenarioId,
            String unitKind,
            String groupId,
            String mode,
            int batchSize,
            String workloadId,
            String heapSpec,
            int forkIndex,
            int executionOrder,
            int iteration,
            String phase,
            String status,
            String errorMessage,
            double elapsedMs,
            int pointCount,
            double throughputPointsPerSec,
            double throughputMiBPerSec,
            int requestCount,
            long totalBytes,
            long maxBatchBytes,
            long minBatchBytes,
            long threadAllocatedBytes,
            long sampledHeapPeakBytes,
            long heapUsedBeforeBytes,
            long heapUsedAfterBytes,
            long oldGenUsedAfterBytes,
            long gcCountDelta,
            long gcTimeMsDelta,
            double gcMaxPauseMs,
            long lastPostGcHeapBytes,
            long lastPostGcOldGenBytes,
            double uptimeStartSec,
            double uptimeEndSec
    ) {
    }

    /**
     * P0 单个独立 JVM fork 单元执行结果。
     */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record UnitResult(
            String unitId,
            int executionOrder,
            String unitKind,
            String scenarioId,
            String groupId,
            String mode,
            int batchSize,
            String workloadId,
            String corpusId,
            int actualPointCount,
            String heapSpec,
            int forkIndex,
            boolean diagnosticMode,
            List<String> jvmArgs,
            int exitCode,
            String status,
            String errorMessage,
            String gcLogPath,
            String jfrPath,
            List<IterationMetric> iterations,
            BenchmarkModels.GcSummary gcSummary,
            QdrantSerializationBenchSupport.HumongousRegionStats humongousRegionStats,
            BenchmarkModels.JfrHotspotSummary jfrSummary,
            QdrantSerializationBenchSupport.JfrCategoryDiagnosis jfrCategoryDiagnosis,
            String startedAtIso,
            String finishedAtIso
    ) {
    }
}

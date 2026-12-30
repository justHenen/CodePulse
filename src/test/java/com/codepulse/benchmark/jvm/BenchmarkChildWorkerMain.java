package com.codepulse.benchmark.jvm;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 独立 JDK 21 子 JVM 基准执行入口。
 * <p>
 * 由 {@link JvmBenchmarkOrchestratorMain} 通过独立进程启动，支持在同一 fork 内串行执行一个或多个场景
 * （小场景串行复用 JVM 避免无谓浪费，大场景与诊断单元独立 fork）。
 * 负责在测量外完成语料定位与旧版本快照准备，严格区分 {@code WARMUP} 与 {@code MEASURE} 阶段，
 * 精确汇总单/多工作线程分配字节数，并在发生 {@link OutOfMemoryError} 或异常时真实落盘记录。
 */
public final class BenchmarkChildWorkerMain {

    private BenchmarkChildWorkerMain() {
    }

    /**
     * 子 JVM 进程主入口。
     *
     * @param args 命令行参数：{@code <projectRoot> <scenarioIdsCsv> <heapSpec> <forkIndex> <diagnosticMode> <unitOutputJson>}
     * @throws Exception 执行或落盘异常
     */
    public static void main(String[] args) throws Exception {
        if (args.length < 6) {
            throw new IllegalArgumentException(
                    "参数不足，期望: <projectRoot> <scenarioIdsCsv> <heapSpec> <forkIndex> <diagnosticMode> <unitOutputJson>");
        }
        suppressVerboseLogging();

        Path projectRoot = Path.of(args[0]).toAbsolutePath().normalize();
        List<String> scenarioIds = List.of(args[1].split(","));
        String heapSpec = args[2];
        int forkIndex = Integer.parseInt(args[3]);
        boolean diagnosticMode = Boolean.parseBoolean(args[4]);
        Path outputJson = Path.of(args[5]).toAbsolutePath().normalize();

        String startedAt = Instant.now().toString();
        Map<String, BenchmarkModels.ScenarioSpec> allScenarios = JvmBenchmarkOrchestratorMain.standardScenarioMap();
        Map<String, BenchmarkModels.CorpusSpec> allCorpora = BenchmarkCorpusManager.standardSpecs();
        BenchmarkCorpusManager corpusManager = new BenchmarkCorpusManager(projectRoot);

        List<BenchmarkModels.IterationRecord> allIterations = new ArrayList<>();
        String overallStatus = "OK";
        String overallError = "";

        try (JvmMetricsCollector collector = new JvmMetricsCollector()) {
            for (String scenarioId : scenarioIds) {
                BenchmarkModels.ScenarioSpec scenario = allScenarios.get(scenarioId.trim());
                if (scenario == null) {
                    throw new IllegalArgumentException("未知场景 ID: " + scenarioId);
                }
                BenchmarkModels.CorpusSpec targetCorpus = allCorpora.get(scenario.corpusId());
                if (targetCorpus == null) {
                    throw new IllegalArgumentException("未知语料 ID: " + scenario.corpusId());
                }
                Path corpusDir = corpusManager.ensureCorpusPrepared(targetCorpus);

                // 旧版本快照严格在测量循环外准备，不计入单次实验指标
                BenchmarkPipelineHarness.OldVersionSnapshot oldSnapshot =
                        prepareOldSnapshotOutsideMeasurement(scenario, targetCorpus, allCorpora, corpusManager, corpusDir);

                ScenarioExecOutcome outcome = executeScenarioInCurrentJvm(
                        scenario, targetCorpus, corpusDir, oldSnapshot, heapSpec, forkIndex, collector, allIterations);
                if (!"OK".equals(outcome.status())) {
                    overallStatus = outcome.status();
                    overallError = outcome.errorMessage();
                    if ("OOM".equals(overallStatus)) {
                        break;
                    }
                }
            }
        } catch (OutOfMemoryError oom) {
            overallStatus = "OOM";
            overallError = "OutOfMemoryError: " + (oom.getMessage() == null ? "Java heap space" : oom.getMessage());
        } catch (Throwable ex) {
            overallStatus = "FAILED";
            overallError = ex.getClass().getSimpleName() + ": " + ex.getMessage();
        }

        String finishedAt = Instant.now().toString();
        BenchmarkModels.UnitRunResult partialResult = new BenchmarkModels.UnitRunResult(
                outputJson.getFileName().toString().replace(".json", ""),
                scenarioIds,
                heapSpec,
                forkIndex,
                diagnosticMode,
                List.of(),
                0,
                overallStatus,
                overallError,
                "",
                "",
                allIterations,
                Map.of(),
                Map.of(),
                startedAt,
                finishedAt
        );

        Files.createDirectories(outputJson.getParent());
        ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        mapper.writeValue(outputJson.toFile(), partialResult);
    }

    private static BenchmarkPipelineHarness.OldVersionSnapshot prepareOldSnapshotOutsideMeasurement(
            BenchmarkModels.ScenarioSpec scenario,
            BenchmarkModels.CorpusSpec targetCorpus,
            Map<String, BenchmarkModels.CorpusSpec> allCorpora,
            BenchmarkCorpusManager corpusManager,
            Path targetCorpusDir) {
        if (scenario.oldCorpusId() != null && !scenario.oldCorpusId().isBlank()) {
            BenchmarkModels.CorpusSpec oldSpec = allCorpora.get(scenario.oldCorpusId());
            if (oldSpec == null) {
                throw new IllegalArgumentException("未知旧版本语料 ID: " + scenario.oldCorpusId());
            }
            Path oldDir = corpusManager.ensureCorpusPrepared(oldSpec);
            return BenchmarkPipelineHarness.prepareOldVersionSnapshot(
                    oldDir, 100L, oldSpec.commitSha(), oldSpec.maxFilesLimit());
        }
        if (scenario.controlledReuseRate() > 0) {
            BenchmarkPipelineHarness.OldVersionSnapshot full = BenchmarkPipelineHarness.prepareOldVersionSnapshot(
                    targetCorpusDir, 100L, "controlled-old-" + targetCorpus.commitSha(), targetCorpus.maxFilesLimit());
            return BenchmarkPipelineHarness.sliceControlledReuseSnapshot(full, scenario.controlledReuseRate());
        }
        return BenchmarkPipelineHarness.OldVersionSnapshot.empty();
    }

    private static ScenarioExecOutcome executeScenarioInCurrentJvm(
            BenchmarkModels.ScenarioSpec scenario,
            BenchmarkModels.CorpusSpec targetCorpus,
            Path corpusDir,
            BenchmarkPipelineHarness.OldVersionSnapshot oldSnapshot,
            String heapSpec,
            int forkIndex,
            JvmMetricsCollector collector,
            List<BenchmarkModels.IterationRecord> outRecords) {

        int totalWarmup = scenario.warmupIterations();
        int totalMeasure = scenario.measureIterations();
        int workerCount = Math.max(1, scenario.workerCount());
        int tasksPerIter = Math.max(1, scenario.tasksPerIteration());

        ExecutorService pool = workerCount > 1
                ? Executors.newFixedThreadPool(workerCount, new NamedWorkerThreadFactory("bench-worker-"))
                : null;

        try (BenchmarkPipelineHarness harness = new BenchmarkPipelineHarness(targetCorpus.maxFilesLimit())) {
            int jobCounter = 0;

            for (int w = 1; w <= totalWarmup; w++) {
                jobCounter++;
                BenchmarkModels.IterationRecord rec = runSingleIteration(
                        harness, collector, pool, scenario, targetCorpus, corpusDir, oldSnapshot,
                        heapSpec, forkIndex, w, "WARMUP", workerCount, tasksPerIter, jobCounter);
                outRecords.add(rec);
                if (!"OK".equals(rec.status())) {
                    return new ScenarioExecOutcome(rec.status(), rec.errorMessage());
                }
            }

            for (int m = 1; m <= totalMeasure; m++) {
                jobCounter++;
                BenchmarkModels.IterationRecord rec = runSingleIteration(
                        harness, collector, pool, scenario, targetCorpus, corpusDir, oldSnapshot,
                        heapSpec, forkIndex, m, "MEASURE", workerCount, tasksPerIter, jobCounter);
                outRecords.add(rec);
                if (!"OK".equals(rec.status())) {
                    return new ScenarioExecOutcome(rec.status(), rec.errorMessage());
                }
            }
            return new ScenarioExecOutcome("OK", "");
        } finally {
            if (pool != null) {
                pool.shutdownNow();
            }
        }
    }

    private static BenchmarkModels.IterationRecord runSingleIteration(
            BenchmarkPipelineHarness harness,
            JvmMetricsCollector collector,
            ExecutorService pool,
            BenchmarkModels.ScenarioSpec scenario,
            BenchmarkModels.CorpusSpec targetCorpus,
            Path corpusDir,
            BenchmarkPipelineHarness.OldVersionSnapshot oldSnapshot,
            String heapSpec,
            int forkIndex,
            int iteration,
            String phase,
            int workerCount,
            int tasksPerIter,
            int seqSeed) {

        JvmMetricsCollector.IterationScope scope = collector.beginIteration(
                scenario.scenarioId(), phase, forkIndex, iteration, workerCount);

        long startNanos = System.nanoTime();
        AtomicLong totalWorkerAllocated = new AtomicLong(0L);
        List<BenchmarkPipelineHarness.TaskRunMetrics> taskResults = new ArrayList<>(tasksPerIter);
        String status = "OK";
        String errorMessage = "";

        try {
            if (workerCount == 1 || pool == null) {
                long allocBefore = collector.currentThreadAllocatedBytes();
                for (int t = 0; t < tasksPerIter; t++) {
                    BenchmarkPipelineHarness.TaskRunRequest req = buildTaskRequest(
                            scenario, targetCorpus, corpusDir, oldSnapshot, seqSeed, t);
                    taskResults.add(harness.runSingleIndexTask(req));
                }
                long allocAfter = collector.currentThreadAllocatedBytes();
                if (allocBefore >= 0L && allocAfter >= allocBefore) {
                    totalWorkerAllocated.addAndGet(allocAfter - allocBefore);
                }
            } else {
                List<Callable<BenchmarkPipelineHarness.TaskRunMetrics>> callables = new ArrayList<>(tasksPerIter);
                for (int t = 0; t < tasksPerIter; t++) {
                    final int taskIdx = t;
                    callables.add(() -> {
                        long allocBefore = collector.currentThreadAllocatedBytes();
                        try {
                            BenchmarkPipelineHarness.TaskRunRequest req = buildTaskRequest(
                                    scenario, targetCorpus, corpusDir, oldSnapshot, seqSeed, taskIdx);
                            return harness.runSingleIndexTask(req);
                        } finally {
                            long allocAfter = collector.currentThreadAllocatedBytes();
                            if (allocBefore >= 0L && allocAfter >= allocBefore) {
                                totalWorkerAllocated.addAndGet(allocAfter - allocBefore);
                            }
                        }
                    });
                }
                List<Future<BenchmarkPipelineHarness.TaskRunMetrics>> futures = pool.invokeAll(callables);
                for (Future<BenchmarkPipelineHarness.TaskRunMetrics> f : futures) {
                    taskResults.add(f.get());
                }
            }
        } catch (OutOfMemoryError oom) {
            status = "OOM";
            errorMessage = "OutOfMemoryError: " + (oom.getMessage() == null ? "Java heap space" : oom.getMessage());
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause();
            if (cause instanceof OutOfMemoryError oom) {
                status = "OOM";
                errorMessage = "OutOfMemoryError: " + (oom.getMessage() == null ? "Java heap space" : oom.getMessage());
            } else {
                status = "FAILED";
                errorMessage = (cause != null ? cause.getClass().getSimpleName() + ": " + cause.getMessage()
                        : ex.getMessage());
            }
        } catch (Throwable ex) {
            status = "FAILED";
            errorMessage = ex.getClass().getSimpleName() + ": " + ex.getMessage();
        }

        double elapsedMs = (System.nanoTime() - startNanos) / 1_000_000.0d;

        int fileCount = 0;
        int chunkCount = 0;
        int totalChunksProcessed = 0;
        long builtCount = 0L;
        long builtChars = 0L;
        long reusedCount = 0L;
        long embeddedCount = 0L;
        long embeddedChars = 0L;
        long embeddingBatches = 0L;
        long qdrantBatches = 0L;
        long qdrantBytes = 0L;
        long mysqlBatches = 0L;
        long mysqlRows = 0L;

        for (BenchmarkPipelineHarness.TaskRunMetrics m : taskResults) {
            fileCount = m.fileCount();
            chunkCount = m.chunkCount();
            totalChunksProcessed += m.chunkCount();
            builtCount += m.embeddingTextBuiltCount();
            builtChars += m.embeddingTextBuiltChars();
            reusedCount += m.reusedChunkCount();
            embeddedCount += m.embeddedChunkCount();
            embeddedChars += m.embeddedChars();
            embeddingBatches += m.embeddingBatches();
            qdrantBatches += m.qdrantBatches();
            qdrantBytes += m.qdrantSerializedBytes();
            mysqlBatches += m.mysqlBatches();
            mysqlRows += m.mysqlRows();
        }

        JvmMetricsCollector.IterationJvmSnapshot snap = scope.finish(totalChunksProcessed, reusedCount, elapsedMs);
        double perTaskMs = taskResults.isEmpty() ? elapsedMs : elapsedMs / taskResults.size();
        double throughput = elapsedMs > 0.0d ? (totalChunksProcessed * 1000.0d) / elapsedMs : 0.0d;

        return new BenchmarkModels.IterationRecord(
                scenario.scenarioId(),
                heapSpec,
                forkIndex,
                iteration,
                phase,
                workerCount,
                taskResults.size(),
                status,
                errorMessage,
                round3(elapsedMs),
                round3(perTaskMs),
                round3(throughput),
                fileCount,
                chunkCount,
                totalChunksProcessed,
                builtCount,
                builtChars,
                reusedCount,
                embeddedCount,
                embeddedChars,
                embeddingBatches,
                qdrantBatches,
                qdrantBytes,
                mysqlBatches,
                mysqlRows,
                totalWorkerAllocated.get(),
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

    private static BenchmarkPipelineHarness.TaskRunRequest buildTaskRequest(
            BenchmarkModels.ScenarioSpec scenario,
            BenchmarkModels.CorpusSpec targetCorpus,
            Path corpusDir,
            BenchmarkPipelineHarness.OldVersionSnapshot oldSnapshot,
            int seqSeed,
            int taskIdx) {
        long jobPk = (long) seqSeed * 100L + taskIdx + 1L;
        String jobId = "bench-" + scenario.scenarioId().toLowerCase() + "-" + jobPk;
        String targetSha = targetCorpus.commitSha() + "-t" + taskIdx;
        boolean forceRebuild = oldSnapshot == null || oldSnapshot.oldSymbols().isEmpty();
        return new BenchmarkPipelineHarness.TaskRunRequest(
                100L + taskIdx,
                "benchmark/" + targetCorpus.corpusId(),
                jobPk,
                jobId,
                corpusDir,
                targetSha,
                forceRebuild,
                oldSnapshot,
                false,
                false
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

    private record ScenarioExecOutcome(String status, String errorMessage) {
    }

    private static final class NamedWorkerThreadFactory implements java.util.concurrent.ThreadFactory {
        private final String prefix;
        private final AtomicInteger counter = new AtomicInteger(0);

        NamedWorkerThreadFactory(String prefix) {
            this.prefix = prefix;
        }

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, prefix + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        }
    }
}

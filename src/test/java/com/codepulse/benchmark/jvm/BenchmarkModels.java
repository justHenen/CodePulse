package com.codepulse.benchmark.jvm;

import java.util.List;
import java.util.Map;

/**
 * JVM 性能实验框架（2A/2B）共享数据模型与序列化结果结构。
 * <p>
 * 用于承载语料规格、实验场景配置、逐次迭代观测指标、GC/Safepoint 日志解析结果、
 * JFR 采样热点归因、单元运行结果与断点续跑清单。
 */
public final class BenchmarkModels {

    private BenchmarkModels() {
    }

    /**
     * 语料规格描述。
     *
     * @param corpusId    语料唯一标识（如 {@code hikaricp-new}、{@code synthetic-L}）
     * @param displayName 展示名称
     * @param repoDirName 本地 {@code work/eval/} 下仓库目录名
     * @param commitSha   源 Git Commit SHA
     * @param synthetic   是否为合成扩增语料
     * @param targetChunks 目标近似切片数（仅合成语料使用，真实语料为 0）
     * @param maxFilesLimit 解析阶段允许的最大文件上限（真实三仓保持 2000，合成 L/XL 专用放宽）
     */
    public record CorpusSpec(
            String corpusId,
            String displayName,
            String repoDirName,
            String commitSha,
            boolean synthetic,
            int targetChunks,
            int maxFilesLimit
    ) {
    }

    /**
     * 单个实验场景规格。
     *
     * @param scenarioId          场景唯一 ID（如 {@code T1_HIKARI_512M}）
     * @param group               场景分组（T1_T2 / T3 / T4 / T5 / T6）
     * @param description         场景中文说明
     * @param corpusId            目标构建语料 ID
     * @param oldCorpusId         增量复用对照的旧版本语料 ID（T3 使用，其他场景为 {@code null}）
     * @param controlledReuseRate 受控复用率（0-100，仅 T4 使用，其他场景为 -1）
     * @param workerCount         并发 Worker 数（1 或 2，T5 为 2）
     * @param tasksPerIteration   单次迭代执行的索引任务数（常规为 1；T5 同负载对比单/双 Worker 均为 2）
     * @param heapSpec            堆大小规格（如 {@code 512m}、{@code 256m}、{@code 1g}）
     * @param warmupIterations    预热迭代次数
     * @param measureIterations   正式测量迭代次数
     * @param forks               独立 JVM fork 数量
     * @param diagnosticOnly      是否为单独运行的 JFR 诊断单元
     */
    public record ScenarioSpec(
            String scenarioId,
            String group,
            String description,
            String corpusId,
            String oldCorpusId,
            int controlledReuseRate,
            int workerCount,
            int tasksPerIteration,
            String heapSpec,
            int warmupIterations,
            int measureIterations,
            int forks,
            boolean diagnosticOnly
    ) {
    }

    /**
     * 单次迭代（预热或正式测量）的原始观测记录。
     *
     * @param scenarioId               场景 ID
     * @param heapSpec                 堆配置（如 {@code 512m}）
     * @param forkIndex                独立 JVM fork 序号（1-based）
     * @param iteration                迭代序号（1-based）
     * @param phase                    阶段标记（{@code WARMUP} 或 {@code MEASURE}）
     * @param workerCount              并发 Worker 数
     * @param tasksExecuted            本次迭代完成的索引任务总数
     * @param status                   执行状态（{@code OK} / {@code OOM} / {@code FAILED}）
     * @param errorMessage             异常或 OOM 摘要（正常为空串）
     * @param elapsedMs                本次迭代总墙钟耗时（毫秒）
     * @param perTaskMeanMs            单任务平均耗时（毫秒）
     * @param throughputChunksPerSec   吞吐量（切片/秒）
     * @param fileCount                单任务解析文件数
     * @param chunkCount               单任务切片总数
     * @param totalChunksProcessed     本次迭代处理的切片总数（含多任务累计）
     * @param embeddingTextBuiltCount  生产代码先全量调用 {@code buildEmbeddingText(4000)} 的总次数
     * @param embeddingTextBuiltChars  全量构建的 Embedding 文本总字符数
     * @param reusedChunkCount         实际指纹复用命中的切片数
     * @param embeddedChunkCount       实际送入模拟 Embedding 端口的切片数
     * @param embeddedChars            实际送入模拟 Embedding 端口的总字符数
     * @param embeddingBatches         模拟 Embedding 批次数量（每批 16）
     * @param qdrantBatches            模拟 Qdrant 序列化批次数量（每批 64）
     * @param qdrantSerializedBytes    模拟 Qdrant 真实 JSON 序列化总字节数
     * @param mysqlBatches             模拟 MySQL 批量写入批次数量（每批 200）
     * @param mysqlRows                模拟 MySQL 批量消费总行数
     * @param threadAllocatedBytes     所有工作线程 {@code ThreadMXBean} 汇总分配字节数
     * @param sampledHeapPeakBytes     迭代内轻量采样观测到的堆峰值（字节，采样估计值）
     * @param heapUsedBeforeBytes      迭代开始前堆已用字节数
     * @param heapUsedAfterBytes       迭代结束后堆已用字节数
     * @param oldGenUsedAfterBytes     迭代结束后老年代已用字节数（未识别时为 -1）
     * @param gcCountDelta             迭代期间 GC 次数增量
     * @param gcTimeMsDelta            迭代期间 GC 累计耗时增量（毫秒）
     * @param gcMaxPauseMs             迭代期间观测到的单次最大 GC 停顿（毫秒）
     * @param lastPostGcHeapBytes      迭代期间末次 GC 后堆占用（字节，无 GC 时为 -1）
     * @param lastPostGcOldGenBytes    迭代期间末次 GC 后老年代占用（字节，无 GC 时为 -1）
     * @param uptimeStartSec           本迭代开始时的 JVM uptime（秒，用于对齐 GC 日志）
     * @param uptimeEndSec             本迭代结束时的 JVM uptime（秒，用于对齐 GC 日志）
     */
    public record IterationRecord(
            String scenarioId,
            String heapSpec,
            int forkIndex,
            int iteration,
            String phase,
            int workerCount,
            int tasksExecuted,
            String status,
            String errorMessage,
            double elapsedMs,
            double perTaskMeanMs,
            double throughputChunksPerSec,
            int fileCount,
            int chunkCount,
            int totalChunksProcessed,
            long embeddingTextBuiltCount,
            long embeddingTextBuiltChars,
            long reusedChunkCount,
            long embeddedChunkCount,
            long embeddedChars,
            long embeddingBatches,
            long qdrantBatches,
            long qdrantSerializedBytes,
            long mysqlBatches,
            long mysqlRows,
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
     * GC 与 Safepoint 日志在正式测量时间窗内的解析汇总。
     * <p>
     * 口径说明：{@code totalGcCount = youngGcCount + mixedGcCount + fullGcCount + remarkCleanupPauseCount}；
     * {@code youngGcCount} 包含 {@code Young (Normal / Concurrent Start / Prepare Mixed)} 且不含 {@code Young (Mixed)}；
     * {@code humongousTriggerGcIds} 与 {@code evacuationFailureGcIds} 均在正式测量窗内按 {@code GC(id)} 去重计数。
     *
     * @param logFile                  GC 日志相对或绝对路径
     * @param windowStartUptimeSec     正式测量窗起始 uptime（秒）
     * @param windowEndUptimeSec       正式测量窗结束 uptime（秒）
     * @param totalGcCount             正式窗口内 GC 相关 STW Pause 总次数（含 Remark 与 Cleanup）
     * @param youngGcCount             Young GC 次数（含 Normal / Concurrent Start / Prepare Mixed，不含 Mixed）
     * @param mixedGcCount             Mixed GC 次数（严格匹配 {@code Young (Mixed)}）
     * @param fullGcCount              Full GC 次数（{@code Pause Full}）
     * @param remarkCleanupPauseCount  Concurrent Mark 阶段的 {@code Pause Remark} 与 {@code Pause Cleanup} 次数
     * @param humongousTriggerGcIds    正式窗口内带 {@code G1 Humongous Allocation} 原因的唯一 GC ID 数量
     * @param evacuationFailureGcIds   正式窗口内带 {@code Evacuation Failure} 标记的唯一 GC ID 数量
     * @param totalGcPauseMs           正式窗口内全部 GC STW 停顿累计时长（毫秒，含 Remark 与 Cleanup）
     * @param maxGcPauseMs             正式窗口内单次最大 GC STW 停顿（毫秒）
     * @param medianGcPauseMs          正式窗口内 GC STW 停顿中位数（毫秒）
     * @param maxPreGcHeapMb           正式窗口内 GC 前堆占用峰值（MiB）
     * @param minPostGcHeapMb          正式窗口内 GC 后堆占用最小值（MiB）
     * @param medianPostGcHeapMb       正式窗口内 GC 后堆占用中位数（MiB）
     * @param maxPostGcHeapMb          正式窗口内 GC 后堆占用最大值（MiB）
     * @param lastPostGcHeapMb         正式窗口内末次 GC 后堆占用（MiB）
     * @param safepointCount           正式窗口内 Safepoint 总次数
     * @param safepointTotalMs         正式窗口内 Safepoint 停顿累计时长（毫秒）
     * @param safepointMaxMs           正式窗口内单次最大 Safepoint 停顿（毫秒）
     */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record GcSummary(
            String logFile,
            double windowStartUptimeSec,
            double windowEndUptimeSec,
            int totalGcCount,
            int youngGcCount,
            int mixedGcCount,
            int fullGcCount,
            int remarkCleanupPauseCount,
            int humongousTriggerGcIds,
            int evacuationFailureGcIds,
            double totalGcPauseMs,
            double maxGcPauseMs,
            double medianGcPauseMs,
            double maxPreGcHeapMb,
            double minPostGcHeapMb,
            double medianPostGcHeapMb,
            double maxPostGcHeapMb,
            double lastPostGcHeapMb,
            int safepointCount,
            double safepointTotalMs,
            double safepointMaxMs
    ) {
    }

    /**
     * 单个 JFR 采样热点条目（分配调用栈、分配类型或 CPU 热点）。
     *
     * @param label   方法/类型/精简调用栈标签
     * @param count   采样命中次数
     * @param weight  估算分配字节数（仅分配热点有效，CPU 热点为 0）
     * @param ratio   占总采样量比例（0.0-1.0）
     */
    public record StackHotspot(
            String label,
            long count,
            long weight,
            double ratio
    ) {
    }

    /**
     * 单个诊断 JFR 文件在正式测量时间窗内的热点归因汇总。
     *
     * @param jfrFile                JFR 文件路径
     * @param scenarioId             场景 ID
     * @param measureMarkerCount     捕获到的正式测量 {@code PhaseMarker} 数量
     * @param totalAllocSamples      正式窗口内对象分配采样总数
     * @param totalSampledAllocBytes 正式窗口内对象分配采样权重估算总字节（采样估计，非精确字节数）
     * @param totalCpuSamples        正式窗口内 CPU {@code ExecutionSample} 采样总数
     * @param topAllocClasses        Top 分配对象类型
     * @param topAllocStacks         Top 分配业务/框架调用栈
     * @param topCpuMethods          Top CPU 热点方法
     * @param topCpuStacks           Top CPU 热点调用栈
     */
    public record JfrHotspotSummary(
            String jfrFile,
            String scenarioId,
            int measureMarkerCount,
            long totalAllocSamples,
            long totalSampledAllocBytes,
            long totalCpuSamples,
            List<StackHotspot> topAllocClasses,
            List<StackHotspot> topAllocStacks,
            List<StackHotspot> topCpuMethods,
            List<StackHotspot> topCpuStacks
    ) {
    }

    /**
     * 单个独立 JVM fork 单元的执行落盘结果。
     *
     * @param unitId           单元唯一 ID（用于断点续跑）
     * @param scenarioIds      本 fork 串行执行的场景 ID 列表
     * @param heapSpec         堆大小配置
     * @param forkIndex        fork 序号
     * @param diagnosticMode   是否开启 JFR profile 诊断
     * @param jvmArgs          实际传入子 JVM 的关键参数
     * @param exitCode         子 JVM 进程退出码
     * @param status           整体状态（{@code OK} / {@code OOM} / {@code FAILED}）
     * @param errorMessage     错误或 OOM 信息
     * @param gcLogPath        GC 与 Safepoint 日志路径
     * @param jfrPath          JFR 文件路径（非诊断模式为空串）
     * @param iterations       逐次迭代记录（含预热与正式测量）
     * @param gcSummaries      按场景划分的正式测量窗 GC 汇总
     * @param jfrSummaries     按场景划分的正式测量窗 JFR 热点汇总
     * @param startedAtIso     开始时间 ISO 字符串
     * @param finishedAtIso    结束时间 ISO 字符串
     */
    public record UnitRunResult(
            String unitId,
            List<String> scenarioIds,
            String heapSpec,
            int forkIndex,
            boolean diagnosticMode,
            List<String> jvmArgs,
            int exitCode,
            String status,
            String errorMessage,
            String gcLogPath,
            String jfrPath,
            List<IterationRecord> iterations,
            Map<String, GcSummary> gcSummaries,
            Map<String, JfrHotspotSummary> jfrSummaries,
            String startedAtIso,
            String finishedAtIso
    ) {
    }

    /**
     * 场景跨 fork 正式测量的聚合统计（中位数与离散度）。
     */
    public record ScenarioAggregate(
            String scenarioId,
            String group,
            String description,
            String heapSpec,
            int workerCount,
            int tasksPerIteration,
            int expectedSamples,
            int okSamples,
            int oomSamples,
            int failedSamples,
            int chunkCount,
            double reuseRatePercent,
            double medianElapsedMs,
            double iqrElapsedMs,
            double minElapsedMs,
            double maxElapsedMs,
            double medianPerTaskMs,
            double medianThroughputChunksPerSec,
            double medianAllocMb,
            double iqrAllocMb,
            double medianSampledPeakHeapMb,
            double maxSampledPeakHeapMb,
            double medianGcCountPerIter,
            double medianGcTimeMsPerIter,
            double maxGcPauseMs,
            double medianPostGcHeapMb,
            double medianPostGcOldGenMb,
            long medianBuiltTexts,
            long medianBuiltChars,
            long medianReusedChunks,
            long medianEmbeddedChunks,
            double medianQdrantJsonMb
    ) {
    }

    /**
     * 断点续跑清单状态。
     */
    public record ManifestState(
            String schemaVersion,
            String updatedAtIso,
            Map<String, String> unitStatusById,
            Map<String, String> unitResultFileById
    ) {
    }
}

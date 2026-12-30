package com.codepulse.benchmark.jvm;

import com.sun.management.GarbageCollectionNotificationInfo;
import com.sun.management.ThreadMXBean;
import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;

import javax.management.Notification;
import javax.management.NotificationEmitter;
import javax.management.NotificationListener;
import javax.management.openmbean.CompositeData;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * JVM 细粒度运行时指标采集器。
 * <p>
 * 负责采集单次迭代期间的多工作线程分配字节数（{@link ThreadMXBean#getThreadAllocatedBytes(long[])}）、
 * 采样堆峰值（明确为低频轮询采样估计）、GC 次数与停顿、GC 后堆与老年代占用，
 * 并在 JFR 中写入自定义 {@link PhaseMarkerEvent} 以严格隔离预热期与正式测量期。
 */
public final class JvmMetricsCollector implements AutoCloseable {

    private final MemoryMXBean memoryMXBean;
    private final ThreadMXBean sunThreadMXBean;
    private final List<MemoryPoolMXBean> oldGenPools;
    private final List<NotificationEmitter> registeredEmitters = new ArrayList<>();
    private final NotificationListener gcListener;

    private final AtomicLong gcCount = new AtomicLong(0L);
    private final AtomicLong gcTotalPauseMs = new AtomicLong(0L);
    private final AtomicLong gcMaxPauseMsMicros = new AtomicLong(0L);
    private final AtomicLong lastPostGcHeapBytes = new AtomicLong(-1L);
    private final AtomicLong lastPostGcOldGenBytes = new AtomicLong(-1L);

    /**
     * 初始化 JVM 指标采集器并注册 GC 通知监听器。
     */
    public JvmMetricsCollector() {
        this.memoryMXBean = ManagementFactory.getMemoryMXBean();
        java.lang.management.ThreadMXBean rawThreadBean = ManagementFactory.getThreadMXBean();
        this.sunThreadMXBean = (rawThreadBean instanceof ThreadMXBean t && t.isThreadAllocatedMemorySupported()) ? t : null;
        if (this.sunThreadMXBean != null && !this.sunThreadMXBean.isThreadAllocatedMemoryEnabled()) {
            this.sunThreadMXBean.setThreadAllocatedMemoryEnabled(true);
        }

        this.oldGenPools = new ArrayList<>();
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP && isOldGenPoolName(pool.getName())) {
                this.oldGenPools.add(pool);
            }
        }

        this.gcListener = this::onGcNotification;
        for (GarbageCollectorMXBean gcBean : ManagementFactory.getGarbageCollectorMXBeans()) {
            if (gcBean instanceof NotificationEmitter emitter) {
                emitter.addNotificationListener(gcListener, null, null);
                registeredEmitters.add(emitter);
            }
        }
    }

    /**
     * 开始单次迭代的指标追踪会话（启动低频堆峰值采样线程并记录起始快照）。
     *
     * @param scenarioId  场景 ID
     * @param phase       阶段（{@code WARMUP} 或 {@code MEASURE}）
     * @param forkIndex   fork 序号
     * @param iteration   迭代序号
     * @param workerCount 工作线程数
     * @return 迭代采样句柄
     */
    public IterationScope beginIteration(String scenarioId, String phase, int forkIndex, int iteration, int workerCount) {
        gcMaxPauseMsMicros.set(0L);
        lastPostGcHeapBytes.set(-1L);
        lastPostGcOldGenBytes.set(-1L);

        long startGcCount = gcCount.get();
        long startGcTimeMs = gcTotalPauseMs.get();
        long heapBefore = memoryMXBean.getHeapMemoryUsage().getUsed();
        double uptimeStartSec = ManagementFactory.getRuntimeMXBean().getUptime() / 1000.0d;

        PhaseMarkerEvent jfrEvent = new PhaseMarkerEvent();
        jfrEvent.scenarioId = scenarioId;
        jfrEvent.phase = phase;
        jfrEvent.forkIndex = forkIndex;
        jfrEvent.iteration = iteration;
        jfrEvent.workerCount = workerCount;
        jfrEvent.begin();

        return new IterationScope(
                jfrEvent,
                startGcCount,
                startGcTimeMs,
                heapBefore,
                uptimeStartSec
        );
    }

    /**
     * 读取指定工作线程集合当前的累计分配字节总和。
     *
     * @param threadIds 工作线程 ID 列表
     * @return 汇总分配字节数（不可用时返回 -1）
     */
    public long sumThreadAllocatedBytes(Collection<Long> threadIds) {
        if (sunThreadMXBean == null || threadIds == null || threadIds.isEmpty()) {
            return -1L;
        }
        long[] ids = new long[threadIds.size()];
        int idx = 0;
        for (Long id : threadIds) {
            ids[idx++] = id;
        }
        long[] allocated = sunThreadMXBean.getThreadAllocatedBytes(ids);
        long sum = 0L;
        for (long bytes : allocated) {
            if (bytes > 0L) {
                sum += bytes;
            }
        }
        return sum;
    }

    /**
     * 读取当前线程的累计分配字节数。
     *
     * @return 当前线程分配字节数（不可用时返回 -1）
     */
    public long currentThreadAllocatedBytes() {
        if (sunThreadMXBean == null) {
            return -1L;
        }
        return sunThreadMXBean.getCurrentThreadAllocatedBytes();
    }

    /**
     * 读取当前老年代已用字节数。
     *
     * @return 老年代占用字节数（未识别时返回 -1）
     */
    public long currentOldGenUsedBytes() {
        if (oldGenPools.isEmpty()) {
            return -1L;
        }
        long sum = 0L;
        for (MemoryPoolMXBean pool : oldGenPools) {
            MemoryUsage usage = pool.getUsage();
            if (usage != null && usage.getUsed() >= 0L) {
                sum += usage.getUsed();
            }
        }
        return sum;
    }

    private void onGcNotification(Notification notification, Object handback) {
        if (!GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION.equals(notification.getType())) {
            return;
        }
        GarbageCollectionNotificationInfo info =
                GarbageCollectionNotificationInfo.from((CompositeData) notification.getUserData());
        long durationMs = info.getGcInfo().getDuration();
        gcCount.incrementAndGet();
        gcTotalPauseMs.addAndGet(durationMs);
        long durationMicros = durationMs * 1000L;
        gcMaxPauseMsMicros.accumulateAndGet(durationMicros, Math::max);

        Map<String, MemoryUsage> after = info.getGcInfo().getMemoryUsageAfterGc();
        if (after != null && !after.isEmpty()) {
            long totalHeapAfter = 0L;
            long oldAfter = 0L;
            boolean sawOld = false;
            for (Map.Entry<String, MemoryUsage> entry : after.entrySet()) {
                String poolName = entry.getKey();
                MemoryUsage usage = entry.getValue();
                if (usage == null || usage.getUsed() < 0L) {
                    continue;
                }
                if (isHeapPoolName(poolName)) {
                    totalHeapAfter += usage.getUsed();
                }
                if (isOldGenPoolName(poolName)) {
                    oldAfter += usage.getUsed();
                    sawOld = true;
                }
            }
            if (totalHeapAfter > 0L) {
                lastPostGcHeapBytes.set(totalHeapAfter);
            }
            if (sawOld) {
                lastPostGcOldGenBytes.set(oldAfter);
            }
        }
    }

    private static boolean isOldGenPoolName(String name) {
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.contains("old gen") || lower.contains("tenured");
    }

    private static boolean isHeapPoolName(String name) {
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.contains("eden") || lower.contains("survivor") || lower.contains("old gen") || lower.contains("tenured");
    }

    @Override
    public void close() {
        for (NotificationEmitter emitter : registeredEmitters) {
            try {
                emitter.removeNotificationListener(gcListener);
            } catch (Exception ignored) {
                // 忽略注销监听异常
            }
        }
        registeredEmitters.clear();
    }

    /**
     * 单次迭代指标采集作用域。
     */
    public final class IterationScope {
        private final PhaseMarkerEvent jfrEvent;
        private final long startGcCount;
        private final long startGcTimeMs;
        private final long heapBeforeBytes;
        private final double uptimeStartSec;
        private final AtomicBoolean sampling = new AtomicBoolean(true);
        private final AtomicLong sampledPeakHeapBytes;
        private final Thread samplerThread;

        private IterationScope(PhaseMarkerEvent jfrEvent,
                               long startGcCount,
                               long startGcTimeMs,
                               long heapBeforeBytes,
                               double uptimeStartSec) {
            this.jfrEvent = jfrEvent;
            this.startGcCount = startGcCount;
            this.startGcTimeMs = startGcTimeMs;
            this.heapBeforeBytes = heapBeforeBytes;
            this.uptimeStartSec = uptimeStartSec;
            this.sampledPeakHeapBytes = new AtomicLong(heapBeforeBytes);
            this.samplerThread = new Thread(() -> {
                while (sampling.get()) {
                    long used = memoryMXBean.getHeapMemoryUsage().getUsed();
                    sampledPeakHeapBytes.accumulateAndGet(used, Math::max);
                    try {
                        Thread.sleep(5L);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }, "bench-heap-sampler");
            this.samplerThread.setDaemon(true);
            this.samplerThread.start();
        }

        /**
         * 结束单次迭代采集并提交 JFR 阶段标记事件。
         *
         * @param chunks       本次处理切片数
         * @param reusedChunks 复用切片数
         * @param elapsedMs    迭代耗时（毫秒）
         * @return 迭代 JVM 指标快照
         */
        public IterationJvmSnapshot finish(int chunks, long reusedChunks, double elapsedMs) {
            sampling.set(false);
            samplerThread.interrupt();
            try {
                samplerThread.join(200L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }

            long heapAfter = memoryMXBean.getHeapMemoryUsage().getUsed();
            sampledPeakHeapBytes.accumulateAndGet(heapAfter, Math::max);
            long oldGenAfter = currentOldGenUsedBytes();
            double uptimeEndSec = ManagementFactory.getRuntimeMXBean().getUptime() / 1000.0d;

            jfrEvent.chunks = chunks;
            jfrEvent.reusedChunks = reusedChunks;
            jfrEvent.elapsedMs = elapsedMs;
            jfrEvent.end();
            jfrEvent.commit();

            return new IterationJvmSnapshot(
                    sampledPeakHeapBytes.get(),
                    heapBeforeBytes,
                    heapAfter,
                    oldGenAfter,
                    gcCount.get() - startGcCount,
                    gcTotalPauseMs.get() - startGcTimeMs,
                    gcMaxPauseMsMicros.get() / 1000.0d,
                    lastPostGcHeapBytes.get(),
                    lastPostGcOldGenBytes.get(),
                    uptimeStartSec,
                    uptimeEndSec
            );
        }
    }

    /**
     * 单次迭代 JVM 观测快照。
     */
    public record IterationJvmSnapshot(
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
     * 自定义 JFR 阶段标记事件：用于在 JFR 离线读取时严格分离预热（WARMUP）与正式测量（MEASURE）。
     */
    @Name("codepulse.benchmark.PhaseMarker")
    @Label("CodePulse Benchmark Phase Marker")
    @Category("CodePulse Benchmark")
    @Description("标记 JVM 性能基准测试的预热期与正式测量期边界")
    public static class PhaseMarkerEvent extends Event {
        @Label("Scenario ID")
        public String scenarioId;

        @Label("Phase")
        public String phase;

        @Label("Fork Index")
        public int forkIndex;

        @Label("Iteration")
        public int iteration;

        @Label("Worker Count")
        public int workerCount;

        @Label("Chunks")
        public int chunks;

        @Label("Reused Chunks")
        public long reusedChunks;

        @Label("Elapsed Ms")
        public double elapsedMs;
    }
}

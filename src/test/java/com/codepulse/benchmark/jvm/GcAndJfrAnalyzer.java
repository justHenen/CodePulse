package com.codepulse.benchmark.jvm;

import jdk.jfr.consumer.RecordedClass;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordingFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GC/Safepoint 日志解析器与 JDK 21 JFR 离线热点读取器。
 * <p>
 * 严格按正式测量时间窗（GC 日志按 uptime 秒边界，JFR 按 {@code codepulse.benchmark.PhaseMarker}
 * 中 {@code phase=MEASURE} 事件时间区间）过滤预热期，输出可审计的 GC 次数/停顿/回收后堆占用
 * 以及真实的分配调用栈与 CPU 热点。
 */
public final class GcAndJfrAnalyzer {

    private static final Pattern UPTIME_PATTERN = Pattern.compile("\\[([0-9]+\\.[0-9]+)s\\]");
    private static final Pattern GC_PAUSE_LINE_PATTERN = Pattern.compile(
            "GC\\((\\d+)\\)\\s+Pause\\s+(.+?)\\s+(\\d+)M->(\\d+)M\\((\\d+)M\\)\\s+([0-9]+\\.[0-9]+)ms");
    private static final Pattern SAFEPOINT_STOP_PATTERN = Pattern.compile(
            "Safepoint\\s+\"[^\"]*\".*Total:\\s+([0-9]+(?:\\.[0-9]+)?)\\s+(ns|s)\\b");
    private static final Pattern SAFEPOINT_ALT_PATTERN = Pattern.compile(
            "Total time for which application threads were stopped:\\s+([0-9]+\\.[0-9]+)\\s+seconds");

    private GcAndJfrAnalyzer() {
    }

    /**
     * 解析 {@code -Xlog:gc*,safepoint} 日志在指定正式测量 uptime 窗口内的 GC 与 Safepoint 统计。
     *
     * @param gcLogFile            GC 日志文件路径
     * @param windowStartUptimeSec 正式测量开始 uptime（秒）
     * @param windowEndUptimeSec   正式测量结束 uptime（秒）
     * @return 解析后的 GC 与 Safepoint 汇总
     */
    public static BenchmarkModels.GcSummary parseGcLog(Path gcLogFile,
                                                       double windowStartUptimeSec,
                                                       double windowEndUptimeSec) {
        if (gcLogFile == null || !Files.isRegularFile(gcLogFile)) {
            return emptyGcSummary(gcLogFile == null ? "" : gcLogFile.toString(), windowStartUptimeSec, windowEndUptimeSec);
        }
        try {
            List<String> lines = Files.readAllLines(gcLogFile, StandardCharsets.UTF_8);
            return parseGcLogLines(gcLogFile.toString(), lines, windowStartUptimeSec, windowEndUptimeSec);
        } catch (IOException ex) {
            throw new IllegalStateException("读取 GC 日志失败: " + gcLogFile, ex);
        }
    }

    /**
     * 直接解析 GC 日志行列表（便于单元测试独立验证）。
     *
     * @param logLabel             日志标识
     * @param lines                日志行列表
     * @param windowStartUptimeSec 窗口起始 uptime（秒）
     * @param windowEndUptimeSec   窗口结束 uptime（秒）
     * @return 解析汇总
     */
    public static BenchmarkModels.GcSummary parseGcLogLines(String logLabel,
                                                            List<String> lines,
                                                            double windowStartUptimeSec,
                                                            double windowEndUptimeSec) {
        int totalGc = 0;
        int youngGc = 0;
        int mixedGc = 0;
        int fullGc = 0;
        int remarkCleanup = 0;
        Set<Integer> humongousGcIds = new HashSet<>();
        Set<Integer> evacFailGcIds = new HashSet<>();
        double totalPauseMs = 0.0d;
        double maxPauseMs = 0.0d;
        double maxPreHeapMb = 0.0d;
        List<Double> pauses = new ArrayList<>();
        List<Double> postHeaps = new ArrayList<>();

        int safepointCount = 0;
        double safepointTotalMs = 0.0d;
        double safepointMaxMs = 0.0d;

        for (String line : lines) {
            Matcher uptimeMatcher = UPTIME_PATTERN.matcher(line);
            if (!uptimeMatcher.find()) {
                continue;
            }
            double uptime = Double.parseDouble(uptimeMatcher.group(1));
            if (uptime < windowStartUptimeSec || uptime > windowEndUptimeSec) {
                continue;
            }

            Matcher gcMatcher = GC_PAUSE_LINE_PATTERN.matcher(line);
            if (gcMatcher.find()) {
                int gcId = Integer.parseInt(gcMatcher.group(1));
                String kind = gcMatcher.group(2).trim();
                double preMb = Double.parseDouble(gcMatcher.group(3));
                double postMb = Double.parseDouble(gcMatcher.group(4));
                double pauseMs = Double.parseDouble(gcMatcher.group(6));
                totalGc++;
                if (kind.startsWith("Full")) {
                    fullGc++;
                } else if (kind.startsWith("Remark") || kind.startsWith("Cleanup")) {
                    remarkCleanup++;
                } else if (kind.contains("(Mixed)")) {
                    // 仅严格匹配 Young (Mixed)；Young (Prepare Mixed) 归类为 Young GC
                    mixedGc++;
                } else if (kind.startsWith("Young")) {
                    youngGc++;
                }
                if (kind.contains("G1 Humongous Allocation")) {
                    humongousGcIds.add(gcId);
                }
                if (kind.contains("Evacuation Failure")) {
                    evacFailGcIds.add(gcId);
                }
                totalPauseMs += pauseMs;
                maxPauseMs = Math.max(maxPauseMs, pauseMs);
                maxPreHeapMb = Math.max(maxPreHeapMb, preMb);
                pauses.add(pauseMs);
                postHeaps.add(postMb);
                continue;
            }

            Matcher spMatcher = SAFEPOINT_STOP_PATTERN.matcher(line);
            if (spMatcher.find()) {
                double rawVal = Double.parseDouble(spMatcher.group(1));
                double spMs = "ns".equals(spMatcher.group(2)) ? rawVal / 1_000_000.0d : rawVal * 1000.0d;
                safepointCount++;
                safepointTotalMs += spMs;
                safepointMaxMs = Math.max(safepointMaxMs, spMs);
                continue;
            }
            Matcher spAlt = SAFEPOINT_ALT_PATTERN.matcher(line);
            if (spAlt.find()) {
                double spMs = Double.parseDouble(spAlt.group(1)) * 1000.0d;
                safepointCount++;
                safepointTotalMs += spMs;
                safepointMaxMs = Math.max(safepointMaxMs, spMs);
            }
        }

        double minPost = postHeaps.isEmpty() ? 0.0d : Collections.min(postHeaps);
        double maxPost = postHeaps.isEmpty() ? 0.0d : Collections.max(postHeaps);
        double lastPost = postHeaps.isEmpty() ? 0.0d : postHeaps.get(postHeaps.size() - 1);

        return new BenchmarkModels.GcSummary(
                logLabel,
                windowStartUptimeSec,
                windowEndUptimeSec,
                totalGc,
                youngGc,
                mixedGc,
                fullGc,
                remarkCleanup,
                humongousGcIds.size(),
                evacFailGcIds.size(),
                round3(totalPauseMs),
                round3(maxPauseMs),
                round3(median(pauses)),
                round3(maxPreHeapMb),
                round3(minPost),
                round3(median(postHeaps)),
                round3(maxPost),
                round3(lastPost),
                safepointCount,
                round3(safepointTotalMs),
                round3(safepointMaxMs)
        );
    }

    /**
     * 读取诊断 JFR 文件，严格按 {@code codepulse.benchmark.PhaseMarker}（{@code phase=MEASURE}）
     * 过滤正式测量期，提取真实分配对象类型、分配调用栈与 CPU 热点。
     *
     * @param jfrFile    JFR 文件路径
     * @param scenarioId 目标场景 ID
     * @param topN       每类热点返回的 Top N 条目数
     * @return JFR 热点归因汇总
     */
    public static BenchmarkModels.JfrHotspotSummary analyzeJfr(Path jfrFile, String scenarioId, int topN) {
        if (jfrFile == null || !Files.isRegularFile(jfrFile)) {
            return new BenchmarkModels.JfrHotspotSummary(
                    jfrFile == null ? "" : jfrFile.toString(),
                    scenarioId, 0, 0L, 0L, 0L, List.of(), List.of(), List.of(), List.of());
        }

        List<TimeWindow> measureWindows = new ArrayList<>();
        try (RecordingFile rf = new RecordingFile(jfrFile)) {
            while (rf.hasMoreEvents()) {
                RecordedEvent ev = rf.readEvent();
                if ("codepulse.benchmark.PhaseMarker".equals(ev.getEventType().getName())) {
                    String evScenario = ev.getString("scenarioId");
                    String phase = ev.getString("phase");
                    if ("MEASURE".equals(phase) && (scenarioId == null || scenarioId.equals(evScenario))) {
                        measureWindows.add(new TimeWindow(ev.getStartTime(), ev.getEndTime()));
                    }
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("读取 JFR 阶段标记事件失败: " + jfrFile, ex);
        }

        Map<String, CounterWeight> allocClassCounts = new HashMap<>();
        Map<String, CounterWeight> allocStackCounts = new HashMap<>();
        Map<String, CounterWeight> cpuMethodCounts = new HashMap<>();
        Map<String, CounterWeight> cpuStackCounts = new HashMap<>();

        long totalAllocSamples = 0L;
        long totalSampledAllocBytes = 0L;
        long totalCpuSamples = 0L;

        try (RecordingFile rf = new RecordingFile(jfrFile)) {
            while (rf.hasMoreEvents()) {
                RecordedEvent ev = rf.readEvent();
                String name = ev.getEventType().getName();
                if (!isInsideAnyWindow(ev.getStartTime(), measureWindows)) {
                    continue;
                }
                if ("jdk.ObjectAllocationSample".equals(name)
                        || "jdk.ObjectAllocationInNewTLAB".equals(name)
                        || "jdk.ObjectAllocationOutsideTLAB".equals(name)) {
                    long weight = extractAllocWeight(ev, name);
                    totalAllocSamples++;
                    totalSampledAllocBytes += weight;

                    RecordedClass objClass = ev.getClass("objectClass");
                    String className = objClass != null ? objClass.getName() : "<unknown>";
                    allocClassCounts.computeIfAbsent(className, k -> new CounterWeight()).add(1L, weight);

                    String stackKey = summarizeStackTrace(ev.getStackTrace());
                    allocStackCounts.computeIfAbsent(stackKey, k -> new CounterWeight()).add(1L, weight);
                } else if ("jdk.ExecutionSample".equals(name)) {
                    totalCpuSamples++;
                    RecordedStackTrace st = ev.getStackTrace();
                    String topMethod = extractTopMethod(st);
                    cpuMethodCounts.computeIfAbsent(topMethod, k -> new CounterWeight()).add(1L, 0L);

                    String stackKey = summarizeStackTrace(st);
                    cpuStackCounts.computeIfAbsent(stackKey, k -> new CounterWeight()).add(1L, 0L);
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("读取 JFR 热点事件失败: " + jfrFile, ex);
        }

        return new BenchmarkModels.JfrHotspotSummary(
                jfrFile.toString(),
                scenarioId,
                measureWindows.size(),
                totalAllocSamples,
                totalSampledAllocBytes,
                totalCpuSamples,
                toTopHotspots(allocClassCounts, totalSampledAllocBytes, true, topN),
                toTopHotspots(allocStackCounts, totalSampledAllocBytes, true, topN),
                toTopHotspots(cpuMethodCounts, totalCpuSamples, false, topN),
                toTopHotspots(cpuStackCounts, totalCpuSamples, false, topN)
        );
    }

    private static long extractAllocWeight(RecordedEvent ev, String eventName) {
        if ("jdk.ObjectAllocationSample".equals(eventName) && ev.hasField("weight")) {
            return Math.max(0L, ev.getLong("weight"));
        }
        if ("jdk.ObjectAllocationInNewTLAB".equals(eventName) && ev.hasField("tlabSize")) {
            return Math.max(0L, ev.getLong("tlabSize"));
        }
        if (ev.hasField("allocationSize")) {
            return Math.max(0L, ev.getLong("allocationSize"));
        }
        return 0L;
    }

    private static boolean isInsideAnyWindow(Instant ts, List<TimeWindow> windows) {
        if (windows.isEmpty() || ts == null) {
            return false;
        }
        for (TimeWindow w : windows) {
            if (!ts.isBefore(w.start()) && !ts.isAfter(w.end())) {
                return true;
            }
        }
        return false;
    }

    private static String extractTopMethod(RecordedStackTrace st) {
        if (st == null || st.getFrames() == null || st.getFrames().isEmpty()) {
            return "<no-stack>";
        }
        for (RecordedFrame frame : st.getFrames()) {
            if (frame.isJavaFrame() && frame.getMethod() != null) {
                return formatMethod(frame.getMethod());
            }
        }
        RecordedFrame first = st.getFrames().get(0);
        return first.getMethod() != null ? formatMethod(first.getMethod()) : "<native>";
    }

    private static String summarizeStackTrace(RecordedStackTrace st) {
        if (st == null || st.getFrames() == null || st.getFrames().isEmpty()) {
            return "<no-stack>";
        }
        List<String> selected = new ArrayList<>(4);
        String firstJava = null;
        for (RecordedFrame frame : st.getFrames()) {
            if (!frame.isJavaFrame() || frame.getMethod() == null) {
                continue;
            }
            String formatted = formatMethod(frame.getMethod());
            if (firstJava == null) {
                firstJava = formatted;
            }
            if (isKeyDomainFrame(formatted)) {
                if (selected.isEmpty() || !selected.get(selected.size() - 1).equals(formatted)) {
                    selected.add(formatted);
                }
                if (selected.size() >= 4) {
                    break;
                }
            }
        }
        if (selected.isEmpty()) {
            return firstJava != null ? firstJava : "<non-java>";
        }
        // 从调用者到被调用者方向拼接，便于阅读
        Collections.reverse(selected);
        return String.join(" -> ", selected);
    }

    private static boolean isKeyDomainFrame(String methodName) {
        return methodName.startsWith("com.codepulse.")
                || methodName.startsWith("com.github.javaparser.")
                || methodName.startsWith("com.fasterxml.jackson.");
    }

    private static String formatMethod(RecordedMethod method) {
        String typeName = method.getType() != null ? method.getType().getName() : "<unknown>";
        return typeName + "." + method.getName();
    }

    private static List<BenchmarkModels.StackHotspot> toTopHotspots(Map<String, CounterWeight> map,
                                                                    long denominator,
                                                                    boolean sortByWeight,
                                                                    int topN) {
        return map.entrySet().stream()
                .sorted(Comparator.<Map.Entry<String, CounterWeight>>comparingLong(
                        e -> sortByWeight ? e.getValue().weight : e.getValue().count).reversed())
                .limit(topN)
                .map(e -> {
                    long num = sortByWeight ? e.getValue().weight : e.getValue().count;
                    double ratio = denominator > 0L ? (double) num / denominator : 0.0d;
                    return new BenchmarkModels.StackHotspot(e.getKey(), e.getValue().count, e.getValue().weight, round4(ratio));
                })
                .toList();
    }

    private static BenchmarkModels.GcSummary emptyGcSummary(String label, double start, double end) {
        return new BenchmarkModels.GcSummary(
                label, start, end, 0, 0, 0, 0, 0, 0, 0, 0.0d, 0.0d, 0.0d, 0.0d, 0.0d, 0.0d, 0.0d, 0.0d, 0, 0.0d, 0.0d);
    }

    /**
     * 计算列表的中位数。
     *
     * @param values 数值列表
     * @return 中位数（空列表返回 0）
     */
    public static double median(List<Double> values) {
        if (values == null || values.isEmpty()) {
            return 0.0d;
        }
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int n = sorted.size();
        if (n % 2 == 1) {
            return sorted.get(n / 2);
        }
        return (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2.0d;
    }

    /**
     * 计算列表的四分位距（IQR = Q3 - Q1）。
     *
     * @param values 数值列表
     * @return 四分位距
     */
    public static double iqr(List<Double> values) {
        if (values == null || values.size() < 2) {
            return 0.0d;
        }
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        return percentile(sorted, 75.0d) - percentile(sorted, 25.0d);
    }

    /**
     * 计算已排序列表的线性插值百分位数。
     */
    public static double percentile(List<Double> sorted, double p) {
        if (sorted.isEmpty()) {
            return 0.0d;
        }
        if (sorted.size() == 1) {
            return sorted.get(0);
        }
        double rank = (p / 100.0d) * (sorted.size() - 1);
        int lo = (int) Math.floor(rank);
        int hi = (int) Math.ceil(rank);
        if (lo == hi) {
            return sorted.get(lo);
        }
        return sorted.get(lo) + (rank - lo) * (sorted.get(hi) - sorted.get(lo));
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0d) / 1000.0d;
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0d) / 10000.0d;
    }

    private record TimeWindow(Instant start, Instant end) {
    }

    private static final class CounterWeight {
        long count;
        long weight;

        void add(long c, long w) {
            this.count += c;
            this.weight += w;
        }
    }
}

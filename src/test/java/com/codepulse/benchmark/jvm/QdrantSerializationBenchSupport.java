package com.codepulse.benchmark.jvm;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.service.parser.GenericCodeSplitter;
import com.codepulse.service.parser.JavaAstCodeParser;
import com.codepulse.service.parser.ParsedCodeChunk;
import com.codepulse.service.parser.RepositoryCodeParser;
import com.codepulse.service.vector.CodeVectorPoint;
import com.codepulse.service.vector.QdrantUpsertBatchRequestBody;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jdk.jfr.consumer.RecordedClass;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordingFile;
import okhttp3.MediaType;
import okhttp3.RequestBody;
import okio.Buffer;
import okio.BufferedSink;
import okio.Okio;
import okio.Sink;
import okio.Timeout;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 2C P0 Qdrant 向量写入序列化专项基准共用测试辅助类。
 * <p>
 * 负责：
 * <ol>
 *     <li>保留改造前的真实旧路径（{@code LinkedHashMap + objectMapper.writeValueAsString + RequestBody.create(json, JSON)}）仅用于测试对照；</li>
 *     <li>直接调用生产 {@link QdrantUpsertBatchRequestBody} 作为新路径，复用生产 payload 截断与媒体类型定义；</li>
 *     <li>提供有界 8 KiB Okio 计数消费端 {@link CountingDrainSink}，边写边排空绝不积蓄整批字节；</li>
 *     <li>在计时外基于固定语料生成确定性 1024 维非零向量点位，并独立逐点校验新旧路径语义与请求数等价性；</li>
 *     <li>在独立 JFR 诊断单元的正式测量窗内提取细粒度分类热点与大样本（{@code >= 512 KiB}）分布。</li>
 * </ol>
 */
public final class QdrantSerializationBenchSupport {

    /**
     * 期望的 Payload 14 字段严格顺序（与生产接口定义一致）。
     */
    public static final List<String> EXPECTED_PAYLOAD_KEYS = List.of(
            "repoId", "repoKey", "commitSha", "filePath", "language",
            "symbolType", "symbolName", "qualifiedName", "signature",
            "annotations", "calledSymbols", "startLine", "endLine", "content"
    );

    /**
     * G1 512m 堆默认 1 MiB Region 下的 Humongous 门槛（512 KiB）。
     */
    public static final long G1_512M_HUMONGOUS_THRESHOLD_BYTES = 512L * 1024L;

    /**
     * 旧路径独立保留的正文截断上限与媒体类型（不依赖待测新实现常量或方法）。
     */
    private static final int LEGACY_MAX_PAYLOAD_CONTENT_CHARS = 8000;
    private static final MediaType LEGACY_JSON_MEDIA_TYPE = MediaType.get("application/json; charset=utf-8");

    private QdrantSerializationBenchSupport() {
    }

    /**
     * 序列化实现模式：A/B/C 旧 String 路径 vs D/E/F 新生产流式路径。
     */
    public enum SerializationMode {
        /**
         * 改造前真实生产旧路径：构造中间 {@code Map} + {@code objectMapper.writeValueAsString} + {@code RequestBody.create(json, JSON)}。
         */
        LEGACY_STRING,
        /**
         * 改造后真实生产流式路径：{@link QdrantUpsertBatchRequestBody} 直接向 {@link BufferedSink} 流式写入。
         */
        STREAMING
    }

    /**
     * 严格复现改造前生产逻辑构造旧路径 {@link RequestBody}（仅限测试对照使用）。
     *
     * @param objectMapper Jackson 序列化器
     * @param points       向量点位列表
     * @param fromIndex    批次起始下标（含）
     * @param toIndex      批次结束下标（不含）
     * @return 旧路径 {@link RequestBody}
     * @throws IOException JSON 序列化失败时抛出
     */
    public static RequestBody buildLegacyStringRequestBody(ObjectMapper objectMapper,
                                                           List<CodeVectorPoint> points,
                                                           int fromIndex,
                                                           int toIndex) throws IOException {
        List<Map<String, Object>> batchPayload = new ArrayList<>(toIndex - fromIndex);
        for (int i = fromIndex; i < toIndex; i++) {
            CodeVectorPoint p = points.get(i);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("repoId", p.repoId());
            payload.put("repoKey", p.repoKey());
            payload.put("commitSha", p.commitSha());
            payload.put("filePath", p.filePath());
            payload.put("language", p.language());
            payload.put("symbolType", p.symbolType());
            payload.put("symbolName", p.symbolName());
            payload.put("qualifiedName", p.qualifiedName());
            payload.put("signature", p.signature());
            payload.put("annotations", p.annotations());
            payload.put("calledSymbols", p.calledSymbols());
            payload.put("startLine", p.startLine());
            payload.put("endLine", p.endLine());
            payload.put("content", legacyTruncateContent(p.content()));

            Map<String, Object> pointObj = new LinkedHashMap<>();
            pointObj.put("id", p.pointId());
            pointObj.put("vector", p.vector());
            pointObj.put("payload", payload);
            batchPayload.add(pointObj);
        }
        Map<String, Object> bodyMap = Map.of("points", batchPayload);
        String json = objectMapper.writeValueAsString(bodyMap);
        return RequestBody.create(json, LEGACY_JSON_MEDIA_TYPE);
    }

    /**
     * 独立保留改造前的 {@code substring(0, 8000)} 截断规则，避免旧基线调用待测新实现。
     */
    private static String legacyTruncateContent(String content) {
        if (content == null) {
            return "";
        }
        return content.length() <= LEGACY_MAX_PAYLOAD_CONTENT_CHARS
                ? content
                : content.substring(0, LEGACY_MAX_PAYLOAD_CONTENT_CHARS);
    }

    /**
     * 按模式构造真实 {@link RequestBody}。
     *
     * @param mode         序列化模式
     * @param objectMapper Jackson 序列化器
     * @param points       向量点位列表
     * @param fromIndex    批次起始下标（含）
     * @param toIndex      批次结束下标（不含）
     * @return 待写出请求体
     * @throws IOException 构造失败时抛出
     */
    public static RequestBody buildRequestBody(SerializationMode mode,
                                               ObjectMapper objectMapper,
                                               List<CodeVectorPoint> points,
                                               int fromIndex,
                                               int toIndex) throws IOException {
        return switch (mode) {
            case LEGACY_STRING -> buildLegacyStringRequestBody(objectMapper, points, fromIndex, toIndex);
            case STREAMING -> new QdrantUpsertBatchRequestBody(objectMapper, points, fromIndex, toIndex);
        };
    }

    /**
     * 按指定批大小执行完整一轮真实 {@link RequestBody} 生成与有界 Okio 计数 Sink 排空。
     *
     * @param mode         序列化模式
     * @param batchSize    批大小（64 / 32 / 16）
     * @param objectMapper Jackson 序列化器
     * @param points       全部待写入点位
     * @return 本轮请求次数、写出体积与校验和统计
     * @throws IOException 序列化或写出异常
     */
    public static BatchPassMetrics executeBatchSerializationPass(SerializationMode mode,
                                                                 int batchSize,
                                                                 ObjectMapper objectMapper,
                                                                 List<CodeVectorPoint> points) throws IOException {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize 必须为正整数: " + batchSize);
        }
        CountingDrainSink drainSink = new CountingDrainSink();
        int requestCount = 0;
        long maxBatchBytes = 0L;
        long minBatchBytes = Long.MAX_VALUE;

        for (int start = 0; start < points.size(); start += batchSize) {
            int end = Math.min(points.size(), start + batchSize);
            RequestBody body = buildRequestBody(mode, objectMapper, points, start, end);
            long beforeBytes = drainSink.bytesWritten();
            BufferedSink bufferedSink = Okio.buffer(drainSink);
            body.writeTo(bufferedSink);
            bufferedSink.flush();
            long batchBytes = drainSink.bytesWritten() - beforeBytes;
            requestCount++;
            maxBatchBytes = Math.max(maxBatchBytes, batchBytes);
            minBatchBytes = Math.min(minBatchBytes, batchBytes);
        }

        return new BatchPassMetrics(
                requestCount,
                drainSink.bytesWritten(),
                maxBatchBytes,
                requestCount == 0 ? 0L : minBatchBytes,
                drainSink.writeCalls(),
                drainSink.flushCalls(),
                drainSink.checksum()
        );
    }

    /**
     * 供大负载端到端（{@link BenchmarkPipelineHarness}）对照使用的自定义 Qdrant 执行器。
     *
     * @param mode      序列化模式
     * @param batchSize 批大小
     * @return 端到端 Qdrant Upsert 执行器
     */
    public static BenchmarkPipelineHarness.QdrantUpsertExecutor createPipelineQdrantExecutor(
            SerializationMode mode, int batchSize) {
        return (mapper, points) -> {
            try {
                BatchPassMetrics metrics = executeBatchSerializationPass(mode, batchSize, mapper, points);
                return new BenchmarkPipelineHarness.QdrantUpsertStats(
                        metrics.requestCount(), metrics.totalBytes(), metrics.checksum());
            } catch (IOException ex) {
                throw new IllegalStateException("端到端 Qdrant 序列化对照失败: mode=" + mode, ex);
            }
        };
    }

    /**
     * 在测量循环外，基于固定语料与生产解析器构造全部 {@link CodeVectorPoint}（含确定性 1024 维非零单位向量）。
     *
     * @param corpusDir     本地语料根目录
     * @param maxFilesLimit 最大文件数上限
     * @param repoId        仓库 ID
     * @param repoKey       仓库规范名
     * @param commitSha     Commit SHA
     * @return 不可变点位列表
     */
    public static List<CodeVectorPoint> prepareVectorPoints(Path corpusDir,
                                                            int maxFilesLimit,
                                                            long repoId,
                                                            String repoKey,
                                                            String commitSha) {
        CodePulseProperties props = new CodePulseProperties();
        props.getGithub().setMaxFiles(maxFilesLimit);
        RepositoryCodeParser parser = new RepositoryCodeParser(props, new JavaAstCodeParser(), new GenericCodeSplitter());
        RepositoryCodeParser.RepoParseResult parsed = parser.parseRepository(corpusDir);

        List<ParsedCodeChunk> chunks = parsed.chunks();
        List<CodeVectorPoint> points = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            ParsedCodeChunk chunk = chunks.get(i);
            String seed = repoId + "|" + commitSha + "|" + chunk.filePath() + "|"
                    + chunk.startLine() + "|" + chunk.endLine() + "|"
                    + chunk.symbolType().name() + "|" + chunk.qualifiedName() + "|" + i;
            String pointId = UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8)).toString();
            String embeddingText = chunk.buildEmbeddingText(BenchmarkPipelineHarness.EMBEDDING_MAX_CHARS);
            float[] vector = BenchmarkPipelineHarness.deterministicVectorFromText(embeddingText);
            verifyNonZeroUnitVector(vector, i);

            points.add(new CodeVectorPoint(
                    pointId,
                    vector,
                    repoId,
                    repoKey,
                    commitSha,
                    chunk.filePath(),
                    chunk.language(),
                    chunk.symbolType().name(),
                    chunk.symbolName(),
                    chunk.qualifiedName(),
                    chunk.signature(),
                    chunk.annotations(),
                    chunk.calledSymbols(),
                    chunk.startLine(),
                    chunk.endLine(),
                    chunk.content()
            ));
        }
        return List.copyOf(points);
    }

    /**
     * 独立于计时执行逐点、逐批新旧等价性与请求次数核验。
     *
     * @param workloadId   负载标识
     * @param objectMapper Jackson 序列化器
     * @param points       全量点位
     * @param batchSize    批大小
     * @return 核验报告
     * @throws IOException 读写异常
     */
    public static EquivalenceReport verifyPointByPointEquivalence(String workloadId,
                                                                  ObjectMapper objectMapper,
                                                                  List<CodeVectorPoint> points,
                                                                  int batchSize) throws IOException {
        int expectedRequests = (points.size() + batchSize - 1) / batchSize;
        int legacyRequests = 0;
        int streamingRequests = 0;
        int verifiedPoints = 0;
        long verifiedFloatRawBits = 0L;
        int byteExactBatches = 0;
        long legacyTotalBytes = 0L;
        long streamingTotalBytes = 0L;

        for (int start = 0; start < points.size(); start += batchSize) {
            int end = Math.min(points.size(), start + batchSize);

            RequestBody legacyBody = buildLegacyStringRequestBody(objectMapper, points, start, end);
            Buffer legacyBuf = new Buffer();
            legacyBody.writeTo(legacyBuf);
            byte[] legacyBytes = legacyBuf.readByteArray();
            legacyRequests++;
            legacyTotalBytes += legacyBytes.length;

            RequestBody streamingBody = new QdrantUpsertBatchRequestBody(objectMapper, points, start, end);
            Buffer streamingBuf = new Buffer();
            streamingBody.writeTo(streamingBuf);
            byte[] streamingBytes = streamingBuf.readByteArray();
            streamingRequests++;
            streamingTotalBytes += streamingBytes.length;

            if (Arrays.equals(legacyBytes, streamingBytes)) {
                byteExactBatches++;
            }

            JsonNode legacyRoot = objectMapper.readTree(legacyBytes);
            JsonNode streamingRoot = objectMapper.readTree(streamingBytes);
            if (!streamingRoot.equals(legacyRoot)) {
                throw new IllegalStateException("新旧 JSON 语义树不一致: workload=" + workloadId
                        + ", batch=[" + start + "," + end + ")");
            }

            JsonNode legacyArr = legacyRoot.path("points");
            JsonNode streamingArr = streamingRoot.path("points");
            int batchLen = end - start;
            if (!streamingArr.isArray() || streamingArr.size() != batchLen || legacyArr.size() != batchLen) {
                throw new IllegalStateException("批次点位数量不匹配: expected=" + batchLen
                        + ", legacy=" + legacyArr.size() + ", streaming=" + streamingArr.size());
            }

            for (int offset = 0; offset < batchLen; offset++) {
                CodeVectorPoint expected = points.get(start + offset);
                JsonNode actualPt = streamingArr.get(offset);
                JsonNode legacyPt = legacyArr.get(offset);

                verifyFieldOrder(actualPt, List.of("id", "vector", "payload"), workloadId, start + offset);
                JsonNode payload = actualPt.path("payload");
                verifyFieldOrder(payload, EXPECTED_PAYLOAD_KEYS, workloadId, start + offset);

                if (!Objects.equals(expected.pointId(), actualPt.get("id").isNull() ? null : actualPt.get("id").asText())) {
                    throw new IllegalStateException("pointId 不一致 at index=" + (start + offset));
                }

                JsonNode actualVec = actualPt.get("vector");
                JsonNode legacyVec = legacyPt.get("vector");
                float[] expectedVec = expected.vector();
                if (actualVec.size() != expectedVec.length || legacyVec.size() != expectedVec.length) {
                    throw new IllegalStateException("向量维度不一致 at index=" + (start + offset));
                }
                for (int d = 0; d < expectedVec.length; d++) {
                    int expectedBits = Float.floatToRawIntBits(expectedVec[d]);
                    int actualBits = Float.floatToRawIntBits(Float.parseFloat(actualVec.get(d).asText()));
                    int legacyBits = Float.floatToRawIntBits(Float.parseFloat(legacyVec.get(d).asText()));
                    if (actualBits != expectedBits || actualBits != legacyBits) {
                        throw new IllegalStateException("浮点 raw bits 不一致 at point=" + (start + offset)
                                + ", dim=" + d + ": expected=" + expectedBits + ", actual=" + actualBits);
                    }
                    verifiedFloatRawBits++;
                }

                String legacyContent = legacyPt.path("payload").get("content").asText();
                if (!legacyContent.equals(payload.get("content").asText())) {
                    throw new IllegalStateException("payload.content 与独立旧实现解析结果不一致 at point=" + (start + offset));
                }
                if (payload.get("repoId").asLong() != expected.repoId()
                        || !expected.commitSha().equals(payload.get("commitSha").asText())) {
                    throw new IllegalStateException("payload 隔离字段 repoId/commitSha 不一致 at point=" + (start + offset));
                }
                verifiedPoints++;
            }
        }

        if (legacyRequests != expectedRequests || streamingRequests != expectedRequests) {
            throw new IllegalStateException("请求批次数不匹配: expected=" + expectedRequests
                    + ", legacy=" + legacyRequests + ", streaming=" + streamingRequests);
        }
        if (verifiedPoints != points.size()) {
            throw new IllegalStateException("逐点校验总数不匹配: expected=" + points.size() + ", verified=" + verifiedPoints);
        }

        int vectorDim = points.isEmpty() ? 0 : points.get(0).vector().length;
        return new EquivalenceReport(
                workloadId,
                points.size(),
                vectorDim,
                batchSize,
                legacyRequests,
                streamingRequests,
                verifiedPoints,
                verifiedFloatRawBits,
                byteExactBatches,
                expectedRequests,
                legacyTotalBytes,
                streamingTotalBytes
        );
    }

    /**
     * 解析正式测量时间窗内 G1 {@code Humongous regions: X->Y} 占用与回收明细，补充 GC 触发原因口径。
     *
     * @param gcLogFile            GC 日志文件
     * @param windowStartUptimeSec 正式测量起始 uptime（秒）
     * @param windowEndUptimeSec   正式测量结束 uptime（秒）
     * @return Humongous Region 占用与回收统计
     */
    public static HumongousRegionStats parseHumongousRegionStats(Path gcLogFile,
                                                                 double windowStartUptimeSec,
                                                                 double windowEndUptimeSec) {
        if (gcLogFile == null || !Files.isRegularFile(gcLogFile)) {
            return new HumongousRegionStats(0, 0, 0);
        }
        int maxPre = 0;
        int reclaimedSum = 0;
        int gcsWithReclaim = 0;
        java.util.regex.Pattern uptimePattern = java.util.regex.Pattern.compile("\\[([0-9]+\\.[0-9]+)s\\]");
        java.util.regex.Pattern humPattern = java.util.regex.Pattern.compile("Humongous regions:\\s*(\\d+)->(\\d+)");
        try {
            for (String line : Files.readAllLines(gcLogFile, StandardCharsets.UTF_8)) {
                java.util.regex.Matcher um = uptimePattern.matcher(line);
                if (!um.find()) {
                    continue;
                }
                double up = Double.parseDouble(um.group(1));
                if (up < windowStartUptimeSec || up > windowEndUptimeSec) {
                    continue;
                }
                java.util.regex.Matcher hm = humPattern.matcher(line);
                if (hm.find()) {
                    int pre = Integer.parseInt(hm.group(1));
                    int post = Integer.parseInt(hm.group(2));
                    if (pre > maxPre) {
                        maxPre = pre;
                    }
                    if (pre > post) {
                        reclaimedSum += (pre - post);
                        gcsWithReclaim++;
                    }
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("读取 GC 日志 Humongous regions 统计失败: " + gcLogFile, ex);
        }
        return new HumongousRegionStats(maxPre, reclaimedSum, gcsWithReclaim);
    }

    /**
     * 对独立 JFR 诊断文件的正式测量窗（{@code PhaseMarker=MEASURE}）做精细分类归因。
     * <p>
     * 采用与 2B 报告完全一致的可复算口径：检查前 20 帧 Java 栈帧，每事件按最高优先级归入单一桶。
     * 注意：{@code jdk.ObjectAllocationSample.weight} 为 JEP 331 限流采样区间权重估算值，不代表单个对象大小。
     *
     * @param jfrFile    JFR 文件路径
     * @param scenarioId 目标场景 ID
     * @return JFR 分类诊断汇总
     */
    public static JfrCategoryDiagnosis analyzeJfrCategories(Path jfrFile, String scenarioId) {
        if (jfrFile == null || !Files.isRegularFile(jfrFile)) {
            return new JfrCategoryDiagnosis(scenarioId, 0, 0L, 0L, 0L, Map.of(), Map.of(), Map.of());
        }

        List<TimeWindow> windows = new ArrayList<>();
        try (RecordingFile rf = new RecordingFile(jfrFile)) {
            while (rf.hasMoreEvents()) {
                RecordedEvent ev = rf.readEvent();
                if ("codepulse.benchmark.PhaseMarker".equals(ev.getEventType().getName())) {
                    if ("MEASURE".equals(ev.getString("phase"))
                            && (scenarioId == null || scenarioId.equals(ev.getString("scenarioId")))) {
                        windows.add(new TimeWindow(ev.getStartTime(), ev.getEndTime()));
                    }
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("读取 JFR PhaseMarker 失败: " + jfrFile, ex);
        }

        long totalAllocSamples = 0L;
        long totalAllocWeight = 0L;
        long totalCpuSamples = 0L;

        Map<String, Long> allocWeightByCategory = new LinkedHashMap<>();
        Map<String, Long> allocCountByCategory = new LinkedHashMap<>();
        Map<String, Long> cpuCountByCategory = new LinkedHashMap<>();

        try (RecordingFile rf = new RecordingFile(jfrFile)) {
            while (rf.hasMoreEvents()) {
                RecordedEvent ev = rf.readEvent();
                if (!isInsideAnyWindow(ev.getStartTime(), windows)) {
                    continue;
                }
                String name = ev.getEventType().getName();
                if ("jdk.ObjectAllocationSample".equals(name)) {
                    long weight = ev.hasField("weight") ? Math.max(0L, ev.getLong("weight")) : 0L;
                    totalAllocSamples++;
                    totalAllocWeight += weight;
                    String cat = classifyStack(ev.getStackTrace(), ev.getClass("objectClass"));
                    allocWeightByCategory.merge(cat, weight, Long::sum);
                    allocCountByCategory.merge(cat, 1L, Long::sum);
                } else if ("jdk.ExecutionSample".equals(name)) {
                    totalCpuSamples++;
                    String cat = classifyStack(ev.getStackTrace(), null);
                    cpuCountByCategory.merge(cat, 1L, Long::sum);
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("读取 JFR 分类热点失败: " + jfrFile, ex);
        }

        return new JfrCategoryDiagnosis(
                scenarioId,
                windows.size(),
                totalAllocSamples,
                totalAllocWeight,
                totalCpuSamples,
                allocWeightByCategory,
                allocCountByCategory,
                cpuCountByCategory
        );
    }

    private static String classifyStack(RecordedStackTrace st, RecordedClass objClass) {
        if (st == null || st.getFrames() == null || st.getFrames().isEmpty()) {
            return "Other";
        }
        List<String> top20 = new ArrayList<>(20);
        for (RecordedFrame frame : st.getFrames()) {
            if (!frame.isJavaFrame() || frame.getMethod() == null) {
                continue;
            }
            RecordedMethod m = frame.getMethod();
            String typeName = m.getType() != null ? m.getType().getName() : "";
            top20.add(typeName + "." + m.getName());
            if (top20.size() >= 20) {
                break;
            }
        }
        for (String frame : top20) {
            if (frame.contains("FloatToDecimal") || frame.contains("NumberOutput.toString")
                    || frame.contains("Float.toString")) {
                return "FloatTextFormatting (Float.toString / FloatToDecimal)";
            }
        }
        for (String frame : top20) {
            if (frame.contains("okhttp3.RequestBody") || frame.contains("StringCoding")
                    || frame.contains("java.lang.String.getBytes")) {
                return "OkHttp String->UTF8 byte[] (RequestBody.create)";
            }
        }
        for (String frame : top20) {
            if (frame.contains("SegmentedStringWriter") || frame.contains("TextBuffer")
                    || frame.contains("WriterBasedJsonGenerator")) {
                return "Jackson String Buffer (TextBuffer / WriterBasedJsonGenerator)";
            }
        }
        for (String frame : top20) {
            if (frame.contains("UTF8JsonGenerator")) {
                return "Jackson Streaming UTF8JsonGenerator";
            }
        }
        for (String frame : top20) {
            if (frame.contains("LinkedHashMap") || frame.contains("HashMap")
                    || frame.contains("buildLegacyStringRequestBody")) {
                return "Legacy Intermediate Map/List Payload";
            }
        }
        for (String frame : top20) {
            if (frame.contains("okio.")) {
                return "Okio BufferedSink / Segment";
            }
        }
        for (String frame : top20) {
            if (frame.contains("QdrantUpsertBatchRequestBody")) {
                return "Streaming QdrantUpsertBatchRequestBody";
            }
        }
        return objClass != null ? "Other (" + objClass.getName() + ")" : "Other";
    }

    private static boolean isInsideAnyWindow(Instant ts, List<TimeWindow> windows) {
        if (ts == null || windows.isEmpty()) {
            return false;
        }
        for (TimeWindow w : windows) {
            if (!ts.isBefore(w.start()) && !ts.isAfter(w.end())) {
                return true;
            }
        }
        return false;
    }

    private static void verifyFieldOrder(JsonNode node, List<String> expectedOrder, String workloadId, int pointIndex) {
        List<String> actual = new ArrayList<>(expectedOrder.size());
        Iterator<String> it = node.fieldNames();
        while (it.hasNext()) {
            actual.add(it.next());
        }
        if (!actual.equals(expectedOrder)) {
            throw new IllegalStateException("JSON 字段顺序不一致: workload=" + workloadId
                    + ", point=" + pointIndex + ", expected=" + expectedOrder + ", actual=" + actual);
        }
    }

    private static void verifyNonZeroUnitVector(float[] vector, int index) {
        if (vector == null || vector.length != BenchmarkPipelineHarness.VECTOR_DIM) {
            throw new IllegalStateException("向量维度异常 at index=" + index);
        }
        double normSq = 0.0d;
        for (float v : vector) {
            if (!Float.isFinite(v)) {
                throw new IllegalStateException("检测到非有限浮点值 at index=" + index);
            }
            normSq += (double) v * v;
        }
        if (normSq < 0.5d) {
            throw new IllegalStateException("检测到零向量或退化向量 at index=" + index + ", normSq=" + normSq);
        }
    }

    private record TimeWindow(Instant start, Instant end) {
    }

    /**
     * 有界 8 KiB Okio 计数消费端：逐段排空数据并更新校验和，绝不在内存中积蓄整批请求体。
     */
    public static final class CountingDrainSink implements Sink {
        private static final int SCRATCH_BUFFER_SIZE = 8192;

        private final byte[] scratch = new byte[SCRATCH_BUFFER_SIZE];
        private long bytesWritten;
        private long writeCalls;
        private long flushCalls;
        private long closeCalls;
        private long checksum;

        @Override
        public void write(Buffer source, long byteCount) throws IOException {
            writeCalls++;
            long remaining = byteCount;
            while (remaining > 0L) {
                int toRead = (int) Math.min(remaining, scratch.length);
                int read = source.read(scratch, 0, toRead);
                if (read <= 0) {
                    throw new IOException("Okio 计数消费端读取异常: remaining=" + remaining);
                }
                bytesWritten += read;
                checksum = checksum * 31L + (scratch[0] & 0xFFL) + (scratch[read - 1] & 0xFFL) + read;
                remaining -= read;
            }
        }

        @Override
        public void flush() {
            flushCalls++;
        }

        @Override
        public Timeout timeout() {
            return Timeout.NONE;
        }

        @Override
        public void close() {
            closeCalls++;
        }

        /**
         * 返回累计排空字节总数。
         */
        public long bytesWritten() {
            return bytesWritten;
        }

        /**
         * 返回底层 {@code write} 调用次数。
         */
        public long writeCalls() {
            return writeCalls;
        }

        /**
         * 返回底层 {@code flush} 调用次数。
         */
        public long flushCalls() {
            return flushCalls;
        }

        /**
         * 返回底层 {@code close} 调用次数。
         */
        public long closeCalls() {
            return closeCalls;
        }

        /**
         * 返回防死代码消除校验和。
         */
        public long checksum() {
            return checksum;
        }
    }

    /**
     * 单轮批次序列化排空统计。
     */
    public record BatchPassMetrics(
            int requestCount,
            long totalBytes,
            long maxBatchBytes,
            long minBatchBytes,
            long writeCalls,
            long flushCalls,
            long checksum
    ) {
    }

    /**
     * 独立逐点/逐批等价性核验报告。
     */
    public record EquivalenceReport(
            String workloadId,
            int pointCount,
            int vectorDim,
            int batchSize,
            int legacyRequests,
            int streamingRequests,
            int verifiedPoints,
            long verifiedFloatRawBits,
            int byteExactBatches,
            int totalBatches,
            long legacyTotalBytes,
            long streamingTotalBytes
    ) {
    }

    /**
     * 正式测量窗内 G1 Humongous Region 占用与回收明细。
     */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record HumongousRegionStats(
            int maxPreGcHumongousRegions,
            int totalReclaimedHumongousRegions,
            int gcsWithHumongousReclaim
    ) {
    }

    /**
     * 独立 JFR 诊断正式窗分类热点汇总。
     */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record JfrCategoryDiagnosis(
            String scenarioId,
            int measureWindowCount,
            long totalAllocSamples,
            long totalAllocWeightBytes,
            long totalCpuSamples,
            Map<String, Long> allocWeightBytesByCategory,
            Map<String, Long> allocSamplesByCategory,
            Map<String, Long> cpuSamplesByCategory
    ) {
    }
}

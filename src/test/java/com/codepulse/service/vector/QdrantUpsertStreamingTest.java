package com.codepulse.service.vector;

import com.codepulse.config.AiProperties;
import com.codepulse.exception.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.RequestBody;
import okio.Buffer;
import okio.BufferedSink;
import okio.Okio;
import okio.Sink;
import okio.Timeout;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Qdrant 批量 Upsert 流式序列化专项测试。
 * <p>
 * 覆盖真实 OkHttp 对本机回环 {@link HttpServer} 的分块传输（chunked）、65/129 点批次边界、
 * 中途 HTTP/IO 错误立即停止、与既有 {@code writeValueAsString + RequestBody.create} 接口的
 * 字节级与语义级完全等价（含中文/emoji/代理对、特殊转义字符、null、8000 字符截断与浮点 raw bits）、
 * 重复 {@code writeTo} 重放安全以及不关闭借用 {@link BufferedSink} / 不按点 flush 约束。
 */
class QdrantUpsertStreamingTest {

    private static final List<String> EXPECTED_PAYLOAD_KEYS = List.of(
            "repoId", "repoKey", "commitSha", "filePath", "language",
            "symbolType", "symbolName", "qualifiedName", "signature",
            "annotations", "calledSymbols", "startLine", "endLine", "content"
    );
    private static final int LEGACY_MAX_PAYLOAD_CONTENT_CHARS = 8000;
    private static final MediaType LEGACY_JSON_MEDIA_TYPE = MediaType.get("application/json; charset=utf-8");

    private final ObjectMapper objectMapper = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    @Test
    void shouldStreamChunkedOverRealOkHttpFor65And129PointsWithHeadersAndWaitQuery() throws Exception {
        List<CapturedUpsertRequest> captured = new CopyOnWriteArrayList<>();
        server = startLoopbackServer(captured, -1);

        QdrantVectorService service = createService("http://127.0.0.1:" + server.getAddress().getPort(), "secret-key-01");

        // 1. 验证 65 点边界（64 + 1 = 2 批）
        List<CodeVectorPoint> points65 = buildSyntheticPoints(65, 4);
        service.upsertPoints(points65);

        assertThat(captured).hasSize(2);
        assertThat(captured.get(0).pointCount(objectMapper)).isEqualTo(64);
        assertThat(captured.get(1).pointCount(objectMapper)).isEqualTo(1);
        for (CapturedUpsertRequest req : captured) {
            assertThat(req.method()).isEqualTo("PUT");
            assertThat(req.rawPath()).isEqualTo("/collections/codepulse_code_chunks/points");
            assertThat(req.query()).isEqualTo("wait=true");
            assertThat(req.apiKey()).isEqualTo("secret-key-01");
            assertThat(req.contentType()).containsIgnoringCase("application/json");
            assertThat(req.transferEncoding()).isEqualToIgnoringCase("chunked");
            assertThat(req.contentLengthHeader()).isNull();
        }
        assertThat(captured.get(0).rawBody())
                .isEqualTo(serializeLegacyUtf8(points65, 0, 64));
        assertThat(captured.get(1).rawBody())
                .isEqualTo(serializeLegacyUtf8(points65, 64, 65));

        // 2. 验证 129 点边界（64 + 64 + 1 = 3 批）
        captured.clear();
        List<CodeVectorPoint> points129 = buildSyntheticPoints(129, 4);
        service.upsertPoints(points129);

        assertThat(captured).hasSize(3);
        assertThat(captured.get(0).pointCount(objectMapper)).isEqualTo(64);
        assertThat(captured.get(1).pointCount(objectMapper)).isEqualTo(64);
        assertThat(captured.get(2).pointCount(objectMapper)).isEqualTo(1);
        assertThat(captured.get(0).rawBody()).isEqualTo(serializeLegacyUtf8(points129, 0, 64));
        assertThat(captured.get(1).rawBody()).isEqualTo(serializeLegacyUtf8(points129, 64, 128));
        assertThat(captured.get(2).rawBody()).isEqualTo(serializeLegacyUtf8(points129, 128, 129));
    }

    @Test
    void shouldStopImmediatelyWhenSecondBatchReturnsHttpError() throws Exception {
        List<CapturedUpsertRequest> captured = new CopyOnWriteArrayList<>();
        // 第 2 批返回 HTTP 500，第 3 批不得继续发送
        server = startLoopbackServer(captured, 2);

        QdrantVectorService service = createService("http://127.0.0.1:" + server.getAddress().getPort(), "secret-key-02");
        List<CodeVectorPoint> points129 = buildSyntheticPoints(129, 4);

        assertThatThrownBy(() -> service.upsertPoints(points129))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("写入 Qdrant 向量批次失败")
                .hasMessageContaining("HTTP 500")
                .hasMessageContaining("simulated-qdrant-error");

        assertThat(captured).hasSize(2);
        assertThat(captured.get(0).pointCount(objectMapper)).isEqualTo(64);
        assertThat(captured.get(1).pointCount(objectMapper)).isEqualTo(64);
    }

    @Test
    void shouldWrapIoExceptionAndStopRemainingBatchesOnConnectionDrop() throws Exception {
        List<CapturedUpsertRequest> captured = new CopyOnWriteArrayList<>();
        // 第 2 批直接关闭响应体/断开连接触发 IOException，第 3 批不得发送
        HttpServer dropServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger upsertCounter = new AtomicInteger(0);
        dropServer.createContext("/collections/codepulse_code_chunks", exchange -> {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            if ("PUT".equals(method) && path.endsWith("/points")) {
                int ord = upsertCounter.incrementAndGet();
                captured.add(new CapturedUpsertRequest(
                        method, path, exchange.getRequestURI().getRawQuery(),
                        exchange.getRequestHeaders().getFirst("api-key"),
                        exchange.getRequestHeaders().getFirst("Content-Type"),
                        exchange.getRequestHeaders().getFirst("Transfer-Encoding"),
                        exchange.getRequestHeaders().getFirst("Content-Length"),
                        reqBytes
                ));
                if (ord == 2) {
                    // 不发响应头直接关闭连接，使 OkHttp 抛出 IOException
                    exchange.close();
                    return;
                }
            }
            byte[] resp = ("GET".equals(method) && path.endsWith("/codepulse_code_chunks"))
                    ? "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":4}}}}}".getBytes(StandardCharsets.UTF_8)
                    : "{\"result\":{\"status\":\"completed\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        dropServer.start();
        server = dropServer;

        OkHttpClient noRetryClient = new OkHttpClient.Builder().retryOnConnectionFailure(false).build();
        AiProperties props = new AiProperties();
        props.getQdrant().setUrl("http://127.0.0.1:" + dropServer.getAddress().getPort());
        props.getQdrant().setApiKey("secret-key-io");
        props.getQdrant().setCollection("codepulse_code_chunks");
        QdrantVectorService service = new QdrantVectorService(props, noRetryClient, objectMapper);

        List<CodeVectorPoint> points129 = buildSyntheticPoints(129, 4);
        assertThatThrownBy(() -> service.upsertPoints(points129))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("写入 Qdrant 向量批次失败");

        assertThat(captured).hasSize(2);
    }

    @Test
    void shouldMatchLegacyJsonBytesSemanticsOrderTruncationAndFloatRawBitsExactly() throws Exception {
        List<CodeVectorPoint> edgePoints = buildRichEdgeCasePoints();

        // 1. 直接对比新旧 RequestBody 写出的 JSON 语义、键顺序、截断与浮点 raw bits
        //    说明：对于非代理对字符（ASCII/中文 BMP），UTF-8 字节流逐字节一致；对于代理对 emoji（如 🚀），
        //    Jackson UTF8JsonGenerator 默认以标准 JSON \uD83D\uDE80 转义，与 writeValueAsString 的 4 字节 UTF-8
        //    均符合 RFC 8259，反序列化后的 JsonNode 与 Java String 完全一致。
        byte[] legacyBytes = serializeLegacyUtf8(edgePoints, 0, edgePoints.size());
        QdrantUpsertBatchRequestBody streamingBody = new QdrantUpsertBatchRequestBody(objectMapper, edgePoints);
        Buffer streamingBuffer = new Buffer();
        streamingBody.writeTo(streamingBuffer);
        byte[] streamingBytes = streamingBuffer.readByteArray();

        JsonNode legacyTree = objectMapper.readTree(legacyBytes);
        JsonNode streamingTree = objectMapper.readTree(streamingBytes);
        assertThat(streamingTree).isEqualTo(legacyTree);

        // 对不含代理对的中文与特殊字符批次额外校验逐字节完全一致
        List<CodeVectorPoint> bmpSubset = edgePoints.subList(1, edgePoints.size());
        Buffer bmpStreamingBuf = new Buffer();
        new QdrantUpsertBatchRequestBody(objectMapper, bmpSubset).writeTo(bmpStreamingBuf);
        assertThat(bmpStreamingBuf.readByteArray()).isEqualTo(serializeLegacyUtf8(bmpSubset, 0, bmpSubset.size()));

        // 2. 通过真实 OkHttp + 回环 HttpServer 端到端验证接收到的请求体与旧实现语义完全一致
        List<CapturedUpsertRequest> captured = new CopyOnWriteArrayList<>();
        server = startLoopbackServer(captured, -1);
        QdrantVectorService service = createService("http://127.0.0.1:" + server.getAddress().getPort(), "secret-key-03");
        service.upsertPoints(edgePoints);

        assertThat(captured).hasSize(1);
        assertThat(captured.get(0).rawBody()).isEqualTo(streamingBytes);
        JsonNode root = objectMapper.readTree(captured.get(0).rawBody());
        assertThat(root).isEqualTo(legacyTree);

        // 3. 逐点校验键顺序、null 语义、中文/emoji/特殊字符、8000 字符截断与浮点 raw bits
        JsonNode pointsNode = root.path("points");
        assertThat(pointsNode).hasSize(edgePoints.size());

        for (int i = 0; i < edgePoints.size(); i++) {
            CodeVectorPoint expected = edgePoints.get(i);
            JsonNode actual = pointsNode.get(i);

            assertThat(fieldNames(actual)).containsExactly("id", "vector", "payload");
            JsonNode payload = actual.path("payload");
            assertThat(fieldNames(payload)).containsExactlyElementsOf(EXPECTED_PAYLOAD_KEYS);

            if (expected.pointId() == null) {
                assertThat(actual.get("id").isNull()).isTrue();
            } else {
                assertThat(actual.get("id").asText()).isEqualTo(expected.pointId());
            }

            if (expected.vector() == null) {
                assertThat(actual.get("vector").isNull()).isTrue();
            } else {
                JsonNode vecNode = actual.get("vector");
                assertThat(vecNode).hasSize(expected.vector().length);
                for (int j = 0; j < expected.vector().length; j++) {
                    float parsed = Float.parseFloat(vecNode.get(j).asText());
                    assertThat(Float.floatToRawIntBits(parsed))
                            .as("point[%d].vector[%d] raw bits", i, j)
                            .isEqualTo(Float.floatToRawIntBits(expected.vector()[j]));
                }
            }

            assertThat(payload.get("content").asText())
                    .isEqualTo(legacyTree.path("points").get(i).path("payload").path("content").asText());
        }

        // 显式核对截断边界：7999 保留，8000 保留，8001/10000 截为 8000，null 转为 ""
        assertThat(pointsNode.get(0).path("payload").path("content").asText())
                .contains("中文架构", "🚀", "👨‍👩‍👧‍👦", "𠀀", "\"quote\"", "\\slash\\", "\n\r\t\b\f", "\u0000\u001f");
        assertThat(pointsNode.get(1).path("payload").path("content").asText()).isEmpty();
        assertThat(pointsNode.get(1).path("payload").get("repoId").isNull()).isTrue();
        assertThat(pointsNode.get(1).path("payload").get("annotations").isNull()).isTrue();
        assertThat(pointsNode.get(1).path("payload").get("calledSymbols").get(1).isNull()).isTrue();
        assertThat(pointsNode.get(2).path("payload").path("content").asText()).hasSize(7999);
        assertThat(pointsNode.get(3).path("payload").path("content").asText()).hasSize(8000);
        assertThat(pointsNode.get(4).path("payload").path("content").asText()).hasSize(8000);
        assertThat(pointsNode.get(5).get("vector").isNull()).isTrue();
    }

    @Test
    void shouldMatchLegacyUtf8ReplacementWhenTruncationSplitsSurrogatePairWithoutEmittingLoneSurrogate() throws Exception {
        String splitSurrogate = "A".repeat(7999) + "🚀" + "-suffix";
        String intactSurrogateTruncated = "A".repeat(7998) + "🚀" + "-suffix";
        String exact8000WithSurrogate = "A".repeat(7998) + "🚀";
        String len7999WithSurrogate = "A".repeat(7997) + "🚀";
        String asciiTruncated = "A".repeat(7999) + "Z" + "-suffix";

        float[] vec = new float[]{0.1f, 0.2f, 0.3f, 0.4f};
        List<CodeVectorPoint> boundaryPoints = List.of(
                buildContentPoint("pt-split-7999-emoji", vec, splitSurrogate),
                buildContentPoint("pt-intact-7998-emoji-suffix", vec, intactSurrogateTruncated),
                buildContentPoint("pt-exact-7998-emoji", vec, exact8000WithSurrogate),
                buildContentPoint("pt-len-7999-emoji", vec, len7999WithSurrogate),
                buildContentPoint("pt-ascii-8000", vec, asciiTruncated)
        );

        byte[] legacyBytes = serializeLegacyUtf8(boundaryPoints, 0, boundaryPoints.size());
        Buffer streamingBuf = new Buffer();
        new QdrantUpsertBatchRequestBody(objectMapper, boundaryPoints).writeTo(streamingBuf);
        byte[] streamingBytes = streamingBuf.readByteArray();

        // 真实回环 HttpServer 端到端校验
        List<CapturedUpsertRequest> captured = new CopyOnWriteArrayList<>();
        server = startLoopbackServer(captured, -1);
        QdrantVectorService service = createService("http://127.0.0.1:" + server.getAddress().getPort(), "secret-key-surr");
        service.upsertPoints(boundaryPoints);

        assertThat(captured).hasSize(1);
        assertThat(captured.get(0).rawBody()).isEqualTo(streamingBytes);

        // 1. 截断拆开代理对时，新流式路径的原始 JSON 不得发出孤立代理项（如 \uD83D）
        String streamingRawJson = new String(streamingBytes, StandardCharsets.UTF_8);
        JsonNode legacyTree = objectMapper.readTree(legacyBytes);
        JsonNode streamingTree = objectMapper.readTree(streamingBytes);

        assertThat(streamingTree).isEqualTo(legacyTree);

        // 2. 7999 ASCII + 🚀 + suffix：保留旧线上 writeValueAsString + UTF-8 的 '?' 替换行为，无孤立代理项
        String splitExpected = "A".repeat(7999) + "?";
        String splitActual = streamingTree.path("points").get(0).path("payload").path("content").asText();
        assertThat(legacyTree.path("points").get(0).path("payload").path("content").asText()).isEqualTo(splitExpected);
        assertThat(splitActual).isEqualTo(splitExpected);
        assertThat(containsLoneSurrogate(splitActual)).isFalse();
        assertThat(streamingRawJson).doesNotContain("AAAAAAA\\uD83D\"");

        // 3. 7998 ASCII + 🚀 + suffix / 精确 8000 / 7999 / 纯 ASCII 截断均不得被误改
        assertThat(streamingTree.path("points").get(1).path("payload").path("content").asText())
                .isEqualTo("A".repeat(7998) + "🚀");
        assertThat(streamingTree.path("points").get(2).path("payload").path("content").asText())
                .isEqualTo("A".repeat(7998) + "🚀");
        assertThat(streamingTree.path("points").get(3).path("payload").path("content").asText())
                .isEqualTo("A".repeat(7997) + "🚀");
        assertThat(streamingTree.path("points").get(4).path("payload").path("content").asText())
                .isEqualTo("A".repeat(7999) + "Z");
    }

    @Test
    void shouldSupportRepeatedWriteToWithoutClosingSinkOrFlushingPerPoint() throws Exception {
        List<CodeVectorPoint> batch64 = buildSyntheticPoints(64, 128);
        QdrantUpsertBatchRequestBody body = new QdrantUpsertBatchRequestBody(objectMapper, batch64);

        assertThat(body.isOneShot()).isFalse();
        assertThat(body.contentLength()).isEqualTo(-1L);
        assertThat(body.contentType()).isEqualTo(QdrantUpsertBatchRequestBody.JSON_MEDIA_TYPE);

        // 1. 重复 writeTo 重放一致性
        Buffer first = new Buffer();
        Buffer second = new Buffer();
        body.writeTo(first);
        body.writeTo(second);
        byte[] firstBytes = first.readByteArray();
        byte[] secondBytes = second.readByteArray();
        assertThat(firstBytes).isEqualTo(secondBytes);
        assertThat(firstBytes).isEqualTo(serializeLegacyUtf8(batch64, 0, 64));

        // 2. 校验借用 sink 绝不被关闭且绝不每点 flush（64 点批次最多 1 次收尾 flush）
        SpyCountingSink spySink = new SpyCountingSink(-1);
        BufferedSink bufferedSink = Okio.buffer(spySink);
        body.writeTo(bufferedSink);

        assertThat(spySink.closeCount).isZero();
        assertThat(bufferedSink.isOpen()).isTrue();
        assertThat(spySink.flushCount).isLessThanOrEqualTo(1);
        assertThat(spySink.bytesWritten).isEqualTo(firstBytes.length);

        // 3. 中途写出抛 IOException 时仍不得关闭借用 sink
        SpyCountingSink failingSink = new SpyCountingSink(2);
        BufferedSink failingBuffered = Okio.buffer(failingSink);
        assertThatThrownBy(() -> body.writeTo(failingBuffered))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("simulated-sink-write-failure");
        assertThat(failingSink.closeCount).isZero();
        assertThat(failingBuffered.isOpen()).isTrue();
    }

    private QdrantVectorService createService(String baseUrl, String apiKey) {
        AiProperties props = new AiProperties();
        props.getQdrant().setUrl(baseUrl);
        props.getQdrant().setApiKey(apiKey);
        props.getQdrant().setCollection("codepulse_code_chunks");
        return new QdrantVectorService(props, new OkHttpClient(), objectMapper);
    }

    private HttpServer startLoopbackServer(List<CapturedUpsertRequest> captured, int failOnUpsertOrdinal) throws IOException {
        HttpServer httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger upsertCounter = new AtomicInteger(0);
        httpServer.createContext("/collections/codepulse_code_chunks", exchange -> {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getRawQuery();
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();

            int status = 200;
            byte[] respBytes = "{\"result\":{\"status\":\"completed\"}}".getBytes(StandardCharsets.UTF_8);

            if ("GET".equals(method) && path.endsWith("/codepulse_code_chunks")) {
                respBytes = "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":4}}}}}".getBytes(StandardCharsets.UTF_8);
            } else if ("PUT".equals(method) && path.endsWith("/points")) {
                int ord = upsertCounter.incrementAndGet();
                captured.add(new CapturedUpsertRequest(
                        method,
                        path,
                        query,
                        exchange.getRequestHeaders().getFirst("api-key"),
                        exchange.getRequestHeaders().getFirst("Content-Type"),
                        exchange.getRequestHeaders().getFirst("Transfer-Encoding"),
                        exchange.getRequestHeaders().getFirst("Content-Length"),
                        reqBytes
                ));
                if (failOnUpsertOrdinal > 0 && ord == failOnUpsertOrdinal) {
                    status = 500;
                    respBytes = "{\"status\":{\"error\":\"simulated-qdrant-error\"}}".getBytes(StandardCharsets.UTF_8);
                }
            }

            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, respBytes.length);
            exchange.getResponseBody().write(respBytes);
            exchange.close();
        });
        httpServer.start();
        return httpServer;
    }

    private byte[] serializeLegacyUtf8(List<CodeVectorPoint> points, int fromIndex, int toIndex) throws IOException {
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
        String json = objectMapper.writeValueAsString(Map.of("points", batchPayload));
        RequestBody legacyBody = RequestBody.create(json, LEGACY_JSON_MEDIA_TYPE);
        Buffer buffer = new Buffer();
        legacyBody.writeTo(buffer);
        return buffer.readByteArray();
    }

    private static String legacyTruncateContent(String content) {
        if (content == null) {
            return "";
        }
        return content.length() <= LEGACY_MAX_PAYLOAD_CONTENT_CHARS
                ? content
                : content.substring(0, LEGACY_MAX_PAYLOAD_CONTENT_CHARS);
    }

    private static CodeVectorPoint buildContentPoint(String id, float[] vec, String content) {
        return new CodeVectorPoint(
                id, vec, 1001L, "org/repo", "sha-surr-01", "src/Surr.java", "java",
                "CLASS", "Surr", "com.demo.Surr", "public class Surr",
                List.of(), List.of(), 1, 10, content
        );
    }

    private static boolean containsLoneSurrogate(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= s.length() || !Character.isLowSurrogate(s.charAt(i + 1))) {
                    return true;
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return true;
            }
        }
        return false;
    }

    private List<CodeVectorPoint> buildSyntheticPoints(int count, int vectorDim) {
        List<CodeVectorPoint> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            float[] vec = new float[vectorDim];
            for (int d = 0; d < vectorDim; d++) {
                vec[d] = (float) Math.sin((i + 1) * 0.13d + (d + 1) * 0.37d);
            }
            list.add(new CodeVectorPoint(
                    UUID.nameUUIDFromBytes(("pt-" + i).getBytes(StandardCharsets.UTF_8)).toString(),
                    vec,
                    42L + (i % 2),
                    "owner/repo-" + (i % 2),
                    "commit-" + (i % 3),
                    "src/main/java/com/demo/Service" + i + ".java",
                    "java",
                    "METHOD",
                    "handle" + i,
                    "com.demo.Service" + i + "#handle" + i + "()",
                    "public String handle" + i + "(String arg)",
                    List.of("@Override", "@Transactional"),
                    List.of("repo.save", "cache.evict"),
                    i + 1,
                    i + 12,
                    "public String handle" + i + "() { return \"中文-" + i + "\"; }"
            ));
        }
        return list;
    }

    private List<CodeVectorPoint> buildRichEdgeCasePoints() {
        float[] edgeFloats = new float[]{
                0.0f, -0.0f, 1.0f, -1.0f,
                Float.MIN_VALUE, Float.MIN_NORMAL, Float.MAX_VALUE, -Float.MAX_VALUE,
                1.2345679e-20f, -9.876543e20f, 0.33333334f, -0.14285715f
        };
        // 注意：首个点位向量长度为 4，与回环服务端集合配置校验一致；特例浮点向量放在同长度或直接用 12 维集合？
        // 回环服务端 verifyVectorDimension 仅在 GET 响应返回 size=4 时校验 points.get(0).vector().length，
        // 为覆盖 12 组极端浮点 raw bits，拆成 3 个 4 维向量覆盖全部极端浮点值！
        float[] vec0 = Arrays.copyOfRange(edgeFloats, 0, 4);
        float[] vec1 = Arrays.copyOfRange(edgeFloats, 4, 8);
        float[] vec2 = Arrays.copyOfRange(edgeFloats, 8, 12);

        String specialContent = "中文架构说明 🚀🔥👨‍👩‍👧‍👦𠀀 \"quote\" \\slash\\ \n\r\t\b\f \u0000\u001f </script> {json:[1,2]}";
        String len7999 = "A".repeat(7990) + "中文边界长度九字符";
        assertThat(len7999).hasSize(7999);
        String len8000 = "B".repeat(7996) + "边界八千";
        assertThat(len8000).hasSize(8000);
        String len10000 = "C".repeat(7995) + "截断后丢弃部分" + "Z".repeat(1998);
        assertThat(len10000).hasSize(10000);

        return List.of(
                new CodeVectorPoint(
                        "pt-unicode-special",
                        vec0,
                        1001L,
                        "org/中文仓库",
                        "sha-unicode-01",
                        "src/main/java/com/demo/中文路径🚀.java",
                        "java",
                        "METHOD",
                        "run🚀",
                        "com.demo.App#run🚀()",
                        "public void run(String \"a\\b\")",
                        List.of("@中文注解", "@Emoji(\"🔥\")"),
                        List.of("callee.a", "callee.b"),
                        1,
                        42,
                        specialContent
                ),
                new CodeVectorPoint(
                        null,
                        vec1,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        Arrays.asList("call-1", null, "call-3"),
                        0,
                        0,
                        null
                ),
                new CodeVectorPoint(
                        "pt-len-7999",
                        vec2,
                        1001L,
                        "org/repo",
                        "sha-trunc-01",
                        "src/Len7999.java",
                        "java",
                        "CLASS",
                        "Len7999",
                        "com.demo.Len7999",
                        "public class Len7999",
                        List.of(),
                        List.of(),
                        1,
                        100,
                        len7999
                ),
                new CodeVectorPoint(
                        "pt-len-8000",
                        vec1,
                        1001L,
                        "org/repo",
                        "sha-trunc-01",
                        "src/Len8000.java",
                        "java",
                        "CLASS",
                        "Len8000",
                        "com.demo.Len8000",
                        "public class Len8000",
                        List.of("@Exact8000"),
                        List.of(),
                        1,
                        100,
                        len8000
                ),
                new CodeVectorPoint(
                        "pt-len-10000",
                        vec2,
                        1001L,
                        "org/repo",
                        "sha-trunc-01",
                        "src/Len10000.java",
                        "java",
                        "CLASS",
                        "Len10000",
                        "com.demo.Len10000",
                        "public class Len10000",
                        List.of("@Truncated"),
                        List.of("helper"),
                        1,
                        200,
                        len10000
                ),
                new CodeVectorPoint(
                        "pt-null-vector",
                        null,
                        1001L,
                        "org/repo",
                        "sha-nullvec-01",
                        "src/NullVec.java",
                        "java",
                        "CLASS",
                        "NullVec",
                        "com.demo.NullVec",
                        "public class NullVec",
                        List.of(),
                        List.of(),
                        1,
                        5,
                        "class NullVec {}"
                )
        );
    }

    private static List<String> fieldNames(JsonNode objNode) {
        List<String> names = new ArrayList<>();
        Iterator<String> it = objNode.fieldNames();
        while (it.hasNext()) {
            names.add(it.next());
        }
        return names;
    }

    private record CapturedUpsertRequest(
            String method,
            String rawPath,
            String query,
            String apiKey,
            String contentType,
            String transferEncoding,
            String contentLengthHeader,
            byte[] rawBody
    ) {
        int pointCount(ObjectMapper mapper) throws IOException {
            return mapper.readTree(rawBody).path("points").size();
        }
    }

    private static final class SpyCountingSink implements Sink {
        private final int failOnWriteCall;
        private int writeCount;
        private int flushCount;
        private int closeCount;
        private long bytesWritten;

        SpyCountingSink(int failOnWriteCall) {
            this.failOnWriteCall = failOnWriteCall;
        }

        @Override
        public void write(Buffer source, long byteCount) throws IOException {
            writeCount++;
            if (failOnWriteCall > 0 && writeCount == failOnWriteCall) {
                throw new IOException("simulated-sink-write-failure");
            }
            source.skip(byteCount);
            bytesWritten += byteCount;
        }

        @Override
        public void flush() {
            flushCount++;
        }

        @Override
        public Timeout timeout() {
            return Timeout.NONE;
        }

        @Override
        public void close() {
            closeCount++;
            throw new AssertionError("QdrantUpsertBatchRequestBody 不得关闭借用的 BufferedSink");
        }
    }
}

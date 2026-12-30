package com.codepulse.service.vector;

import com.fasterxml.jackson.core.JsonEncoding;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.io.SerializedString;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.MediaType;
import okhttp3.RequestBody;
import okio.BufferedSink;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;

/**
 * Qdrant 批量 Upsert 流式 JSON {@link RequestBody} 实现。
 * <p>
 * 直接复用注入的 {@link ObjectMapper} 在 {@link #writeTo(BufferedSink)} 中按需创建 UTF-8
 * {@link JsonGenerator}，将 {@code [fromIndex, toIndex)} 区间内的 {@link CodeVectorPoint}
 * 逐点流式写入 OkHttp 请求体缓冲槽，避免构造整批中间 {@code Map}、整批大 {@code String}
 * 及二次 {@code byte[]} 编码副本。
 * <p>
 * 协议与生命周期约定：
 * <ul>
 *     <li>{@link #contentLength()} 返回 {@code -1}，由 OkHttp 在 HTTP/1.1 下以分块传输（chunked）发送；</li>
 *     <li>{@link #isOneShot()} 返回 {@code false} 且内部引用不可变，支持 OkHttp 故障重试时安全重放；
 *         <strong>调用方契约</strong>：本请求体零拷贝借用传入的 {@code points} 列表与各点位 {@code float[]} 向量数组，
 *         调用方在单次写入及 OkHttp 重试重放完成前不得修改该列表或数组内容；</li>
 *     <li>显式关闭 {@link JsonGenerator.Feature#AUTO_CLOSE_TARGET}，绝不关闭调用方借出的 {@link BufferedSink}，且不在单点循环内执行 {@code flush}；</li>
 *     <li>保持与既有接口一致的 JSON 字段集合、字段顺序、{@code null} 语义、正文 8000 字符截断规则及浮点精度。</li>
 * </ul>
 */
public final class QdrantUpsertBatchRequestBody extends RequestBody {

    /**
     * Qdrant JSON 请求体标准媒体类型。
     */
    public static final MediaType JSON_MEDIA_TYPE = MediaType.get("application/json; charset=utf-8");

    /**
     * Qdrant Payload {@code content} 字段允许的最大字符数上限。
     */
    public static final int MAX_PAYLOAD_CONTENT_CHARS = 8000;

    private static final SerializedString FIELD_POINTS = new SerializedString("points");
    private static final SerializedString FIELD_ID = new SerializedString("id");
    private static final SerializedString FIELD_VECTOR = new SerializedString("vector");
    private static final SerializedString FIELD_PAYLOAD = new SerializedString("payload");
    private static final SerializedString FIELD_REPO_ID = new SerializedString("repoId");
    private static final SerializedString FIELD_REPO_KEY = new SerializedString("repoKey");
    private static final SerializedString FIELD_COMMIT_SHA = new SerializedString("commitSha");
    private static final SerializedString FIELD_FILE_PATH = new SerializedString("filePath");
    private static final SerializedString FIELD_LANGUAGE = new SerializedString("language");
    private static final SerializedString FIELD_SYMBOL_TYPE = new SerializedString("symbolType");
    private static final SerializedString FIELD_SYMBOL_NAME = new SerializedString("symbolName");
    private static final SerializedString FIELD_QUALIFIED_NAME = new SerializedString("qualifiedName");
    private static final SerializedString FIELD_SIGNATURE = new SerializedString("signature");
    private static final SerializedString FIELD_ANNOTATIONS = new SerializedString("annotations");
    private static final SerializedString FIELD_CALLED_SYMBOLS = new SerializedString("calledSymbols");
    private static final SerializedString FIELD_START_LINE = new SerializedString("startLine");
    private static final SerializedString FIELD_END_LINE = new SerializedString("endLine");
    private static final SerializedString FIELD_CONTENT = new SerializedString("content");

    private final ObjectMapper objectMapper;
    private final List<CodeVectorPoint> points;
    private final int fromIndex;
    private final int toIndex;

    /**
     * 构造覆盖整个列表的 Qdrant 批量 Upsert 流式请求体。
     *
     * @param objectMapper 共享 Jackson 序列化器
     * @param points       待写入的向量点位列表
     */
    public QdrantUpsertBatchRequestBody(ObjectMapper objectMapper, List<CodeVectorPoint> points) {
        this(objectMapper, points, 0, Objects.requireNonNull(points, "points 不能为空").size());
    }

    /**
     * 构造覆盖指定半开区间 {@code [fromIndex, toIndex)} 的 Qdrant 批量 Upsert 流式请求体。
     * <p>
     * 注意：本实现直接借用 {@code points} 列表与其中 {@code float[]} 向量引用以避免额外拷贝，
     * 在写出及可能的 OkHttp 重试重放完成前，调用方不得修改列表结构或底层数组元素。
     *
     * @param objectMapper 共享 Jackson 序列化器
     * @param points       待写入的向量点位列表（写入与重试期间保持不可变）
     * @param fromIndex    起始索引（含）
     * @param toIndex      结束索引（不含）
     */
    public QdrantUpsertBatchRequestBody(ObjectMapper objectMapper,
                                        List<CodeVectorPoint> points,
                                        int fromIndex,
                                        int toIndex) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
        this.points = Objects.requireNonNull(points, "points 不能为空");
        Objects.checkFromToIndex(fromIndex, toIndex, points.size());
        this.fromIndex = fromIndex;
        this.toIndex = toIndex;
    }

    /**
     * 按生产既有规则截断 Payload 正文（{@code null} 转为空串，超长截断至 8000 UTF-16 字符）。
     * <p>
     * 当且仅当 8000 字符截断恰好拆开有效 UTF-16 代理对（如 7999 个 ASCII 后紧接 4 字节 emoji）时，
     * 将截断边界残留的高代理项替换为 {@code '?'}，防止 {@code UTF8JsonGenerator} 写出孤立代理项，
     * 并与旧路径 {@code writeValueAsString + String.getBytes(UTF_8)} 的问号替换语义保持一致。
     *
     * @param content 原始代码切片正文
     * @return 截断保护后的非空正文字符串
     */
    public static String truncateContent(String content) {
        if (content == null) {
            return "";
        }
        if (content.length() <= MAX_PAYLOAD_CONTENT_CHARS) {
            return content;
        }
        if (Character.isHighSurrogate(content.charAt(MAX_PAYLOAD_CONTENT_CHARS - 1))
                && Character.isLowSurrogate(content.charAt(MAX_PAYLOAD_CONTENT_CHARS))) {
            return content.substring(0, MAX_PAYLOAD_CONTENT_CHARS - 1) + '?';
        }
        return content.substring(0, MAX_PAYLOAD_CONTENT_CHARS);
    }

    /**
     * 返回 UTF-8 JSON 媒体类型。
     *
     * @return {@link #JSON_MEDIA_TYPE}
     */
    @Override
    public MediaType contentType() {
        return JSON_MEDIA_TYPE;
    }

    /**
     * 返回未知长度（{@code -1}），避免预序列化测长导致整批缓冲，使 OkHttp 以分块传输流式写出。
     *
     * @return {@code -1L}
     */
    @Override
    public long contentLength() {
        return -1L;
    }

    /**
     * 允许重复调用 {@link #writeTo(BufferedSink)}，保障 OkHttp 连接重试时可无损重放请求体。
     *
     * @return {@code false}
     */
    @Override
    public boolean isOneShot() {
        return false;
    }

    /**
     * 将本批次向量点位流式序列化为 UTF-8 JSON 并写入目标 {@link BufferedSink}。
     * <p>
     * 绝不关闭借用的 {@code sink}，也不在单点循环内执行 {@code flush}；仅在批次全部写完关闭
     * {@link JsonGenerator} 时由其将内部 8 KiB 缓冲刷入 {@code sink} 并回收缓冲区。
     *
     * @param sink OkHttp 或测试调用方提供的目标缓冲槽
     * @throws IOException 流式写出发生 IO 异常时抛出
     */
    @Override
    public void writeTo(BufferedSink sink) throws IOException {
        Objects.requireNonNull(sink, "sink 不能为空");
        try (JsonGenerator gen = objectMapper.createGenerator(sink.outputStream(), JsonEncoding.UTF8)) {
            gen.disable(JsonGenerator.Feature.AUTO_CLOSE_TARGET);
            gen.disable(JsonGenerator.Feature.AUTO_CLOSE_JSON_CONTENT);

            gen.writeStartObject();
            gen.writeFieldName(FIELD_POINTS);
            int batchCount = toIndex - fromIndex;
            gen.writeStartArray(points, batchCount);
            for (int i = fromIndex; i < toIndex; i++) {
                CodeVectorPoint point = Objects.requireNonNull(points.get(i), "向量点位不能为空");
                writePoint(gen, point);
            }
            gen.writeEndArray();
            gen.writeEndObject();
        }
    }

    private static void writePoint(JsonGenerator gen, CodeVectorPoint p) throws IOException {
        gen.writeStartObject();

        // 1. id
        writeNullableStringField(gen, FIELD_ID, p.pointId());

        // 2. vector
        gen.writeFieldName(FIELD_VECTOR);
        float[] vector = p.vector();
        if (vector == null) {
            gen.writeNull();
        } else {
            gen.writeStartArray(vector, vector.length);
            for (int i = 0; i < vector.length; i++) {
                gen.writeNumber(vector[i]);
            }
            gen.writeEndArray();
        }

        // 3. payload（严格保持原有 14 个字段名与顺序）
        gen.writeFieldName(FIELD_PAYLOAD);
        gen.writeStartObject();

        gen.writeFieldName(FIELD_REPO_ID);
        if (p.repoId() == null) {
            gen.writeNull();
        } else {
            gen.writeNumber(p.repoId());
        }

        writeNullableStringField(gen, FIELD_REPO_KEY, p.repoKey());
        writeNullableStringField(gen, FIELD_COMMIT_SHA, p.commitSha());
        writeNullableStringField(gen, FIELD_FILE_PATH, p.filePath());
        writeNullableStringField(gen, FIELD_LANGUAGE, p.language());
        writeNullableStringField(gen, FIELD_SYMBOL_TYPE, p.symbolType());
        writeNullableStringField(gen, FIELD_SYMBOL_NAME, p.symbolName());
        writeNullableStringField(gen, FIELD_QUALIFIED_NAME, p.qualifiedName());
        writeNullableStringField(gen, FIELD_SIGNATURE, p.signature());
        writeNullableStringListField(gen, FIELD_ANNOTATIONS, p.annotations());
        writeNullableStringListField(gen, FIELD_CALLED_SYMBOLS, p.calledSymbols());

        gen.writeFieldName(FIELD_START_LINE);
        gen.writeNumber(p.startLine());
        gen.writeFieldName(FIELD_END_LINE);
        gen.writeNumber(p.endLine());

        gen.writeFieldName(FIELD_CONTENT);
        gen.writeString(truncateContent(p.content()));

        gen.writeEndObject();
        gen.writeEndObject();
    }

    private static void writeNullableStringField(JsonGenerator gen,
                                                 SerializedString fieldName,
                                                 String value) throws IOException {
        gen.writeFieldName(fieldName);
        if (value == null) {
            gen.writeNull();
        } else {
            gen.writeString(value);
        }
    }

    private static void writeNullableStringListField(JsonGenerator gen,
                                                     SerializedString fieldName,
                                                     List<String> values) throws IOException {
        gen.writeFieldName(fieldName);
        if (values == null) {
            gen.writeNull();
            return;
        }
        gen.writeStartArray(values, values.size());
        if (values instanceof RandomAccess) {
            for (int i = 0, size = values.size(); i < size; i++) {
                String item = values.get(i);
                if (item == null) {
                    gen.writeNull();
                } else {
                    gen.writeString(item);
                }
            }
        } else {
            for (String item : values) {
                if (item == null) {
                    gen.writeNull();
                } else {
                    gen.writeString(item);
                }
            }
        }
        gen.writeEndArray();
    }
}

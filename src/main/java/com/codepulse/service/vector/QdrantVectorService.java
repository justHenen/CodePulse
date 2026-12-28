package com.codepulse.service.vector;

import com.codepulse.config.AiProperties;
import com.codepulse.exception.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Qdrant HTTP REST 向量存储服务。
 * <p>
 * 负责自动创建向量集合与关键隔离字段 Payload Index（{@code repoId / commitSha / filePath / language / symbolType / symbolName}），
 * 执行幂等批量 Upsert，并在新 Commit 生效切换完成后安全清理旧 Commit 历史向量。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QdrantVectorService {

    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final int UPSERT_BATCH_SIZE = 64;
    private static final int DELETE_ID_BATCH_SIZE = 200;
    private static final int RETRIEVE_ID_BATCH_SIZE = 200;
    private static final int MAX_PAYLOAD_CONTENT_CHARS = 8000;

    /**
     * AI 与 Qdrant 配置（构造器注入）。
     */
    private final AiProperties aiProperties;

    /**
     * 共享 OkHttp 客户端（构造器注入）。
     */
    private final OkHttpClient okHttpClient;

    /**
     * Jackson 序列化器（构造器注入）。
     */
    private final ObjectMapper objectMapper;

    /**
     * 确保目标向量集合及多仓库/多版本过滤所需的全部 Payload Index 已就绪。
     *
     * @param vectorSize 向量维度（如 BGE-M3 为 1024）
     */
    public void ensureCollectionAndIndexes(int vectorSize) {
        if (vectorSize <= 0) {
            throw new BusinessException(400, "非法向量维度: " + vectorSize);
        }
        String collection = aiProperties.getQdrant().getCollection();
        String url = buildUrl("/collections/" + collection);

        Request getReq = baseRequest(url).get().build();
        try (Response resp = okHttpClient.newCall(getReq).execute()) {
            if (resp.code() == 404) {
                createCollection(collection, vectorSize);
            } else if (!resp.isSuccessful()) {
                throw new BusinessException(502, "检查 Qdrant 集合状态失败: HTTP " + resp.code() + " - " + readBodyQuietly(resp));
            } else {
                verifyVectorDimension(resp, vectorSize, collection);
            }
        } catch (BusinessException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new BusinessException(502, "连接 Qdrant 向量数据库失败: " + ex.getMessage());
        }

        // 幂等创建高频 Pre-filtering 隔离字段 Payload Index
        createPayloadIndex(collection, "repoId", "integer");
        createPayloadIndex(collection, "commitSha", "keyword");
        createPayloadIndex(collection, "filePath", "keyword");
        createPayloadIndex(collection, "language", "keyword");
        createPayloadIndex(collection, "symbolType", "keyword");
        createPayloadIndex(collection, "symbolName", "keyword");
    }

    /**
     * 分批幂等写入代码切片向量与完整元数据。
     *
     * @param points 待写入的向量点位列表
     */
    public void upsertPoints(List<CodeVectorPoint> points) {
        if (points == null || points.isEmpty()) {
            return;
        }
        ensureCollectionAndIndexes(points.get(0).vector().length);

        String collection = aiProperties.getQdrant().getCollection();
        String url = buildUrl("/collections/" + collection + "/points?wait=true");

        for (int start = 0; start < points.size(); start += UPSERT_BATCH_SIZE) {
            int end = Math.min(points.size(), start + UPSERT_BATCH_SIZE);
            List<Map<String, Object>> batchPayload = new ArrayList<>(end - start);
            for (int i = start; i < end; i++) {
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
                payload.put("content", truncateContent(p.content()));

                Map<String, Object> pointObj = new LinkedHashMap<>();
                pointObj.put("id", p.pointId());
                pointObj.put("vector", p.vector());
                pointObj.put("payload", payload);
                batchPayload.add(pointObj);
            }

            Map<String, Object> bodyMap = Map.of("points", batchPayload);
            executeJsonRequest("PUT", url, bodyMap, "写入 Qdrant 向量批次失败");
        }
        log.info("Qdrant 向量入库完成: collection={}, points={}", collection, points.size());
    }

    /**
     * 按 {@code repoId + commitSha} 强隔离条件执行 Qdrant 语义向量检索（严禁跨库/跨版本裸查）。
     *
     * @param repoId         仓库主键 ID（必填）
     * @param commitSha      目标 Commit SHA（必填）
     * @param queryVector    查询问题向量（必填）
     * @param limit          返回条数上限（1 ~ 100）
     * @param languageFilter 可选语言过滤（如 {@code java}）
     * @return 按相似度降序排列的命中列表
     */
    public List<QdrantSearchHit> searchScoped(Long repoId,
                                              String commitSha,
                                              float[] queryVector,
                                              int limit,
                                              String languageFilter) {
        if (repoId == null || commitSha == null || commitSha.isBlank()) {
            throw new BusinessException(400, "Qdrant 语义检索必须同时提供 repoId 与 commitSha 隔离条件");
        }
        if (queryVector == null || queryVector.length == 0) {
            throw new BusinessException(400, "查询向量不能为空");
        }
        int safeLimit = Math.max(1, Math.min(100, limit));
        String collection = aiProperties.getQdrant().getCollection();
        String url = buildUrl("/collections/" + collection + "/points/search");

        List<Map<String, Object>> mustConditions = new ArrayList<>();
        mustConditions.add(Map.of("key", "repoId", "match", Map.of("value", repoId)));
        mustConditions.add(Map.of("key", "commitSha", "match", Map.of("value", commitSha.trim())));
        if (languageFilter != null && !languageFilter.isBlank()) {
            mustConditions.add(Map.of("key", "language", "match", Map.of("value", languageFilter.trim().toLowerCase())));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("vector", queryVector);
        body.put("limit", safeLimit);
        body.put("with_payload", true);
        body.put("with_vector", false);
        body.put("filter", Map.of("must", mustConditions));

        try {
            String json = objectMapper.writeValueAsString(body);
            Request req = baseRequest(url).post(RequestBody.create(json, JSON)).build();
            try (Response resp = okHttpClient.newCall(req).execute()) {
                if (resp.code() == 404) {
                    log.warn("Qdrant 集合 {} 尚不存在，语义检索返回空结果", collection);
                    return List.of();
                }
                if (!resp.isSuccessful()) {
                    throw new BusinessException(502, "Qdrant 语义检索失败: HTTP " + resp.code() + " - " + readBodyQuietly(resp));
                }
                String raw = readBodyQuietly(resp);
                return parseSearchHits(raw, repoId, commitSha.trim());
            }
        } catch (BusinessException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new BusinessException(502, "调用 Qdrant 语义检索接口失败: " + ex.getMessage());
        }
    }

    /**
     * 按 {@code repoId + commitSha} 双重隔离过滤条件删除历史旧版本向量（严禁跨库无条件删除）。
     *
     * @param repoId    仓库主键 ID
     * @param commitSha 待清理的旧 Commit SHA
     */
    public void deleteByRepoAndCommit(Long repoId, String commitSha) {
        if (repoId == null || commitSha == null || commitSha.isBlank()) {
            throw new BusinessException(400, "清理 Qdrant 向量必须同时提供 repoId 与 commitSha");
        }
        String collection = aiProperties.getQdrant().getCollection();
        String url = buildUrl("/collections/" + collection + "/points/delete?wait=true");

        Map<String, Object> filter = Map.of(
                "must", List.of(
                        Map.of("key", "repoId", "match", Map.of("value", repoId)),
                        Map.of("key", "commitSha", "match", Map.of("value", commitSha))
                )
        );
        executeJsonRequest("POST", url, Map.of("filter", filter), "清理旧版本 Qdrant 向量失败");
        log.info("已清理 Qdrant 旧 Commit 向量: collection={}, repoId={}, commitSha={}", collection, repoId, commitSha);
    }

    /**
     * 按点位 UUID 批量取回已持久化的向量数组（用于增量重建索引时复用未变更代码切片的向量，节省 Embedding 成本）。
     *
     * @param pointIds 需要读取旧向量的 Qdrant 点位 ID 列表
     * @return {@code pointId -> float[]} 映射表（未命中的 ID 自动省略）
     */
    public Map<String, float[]> retrieveVectorsByPointIds(List<String> pointIds) {
        if (pointIds == null || pointIds.isEmpty()) {
            return Map.of();
        }
        String collection = aiProperties.getQdrant().getCollection();
        String url = buildUrl("/collections/" + collection + "/points");
        Map<String, float[]> result = new LinkedHashMap<>();

        for (int start = 0; start < pointIds.size(); start += RETRIEVE_ID_BATCH_SIZE) {
            List<String> batch = pointIds.subList(start, Math.min(pointIds.size(), start + RETRIEVE_ID_BATCH_SIZE));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ids", batch);
            body.put("with_payload", false);
            body.put("with_vector", true);
            try {
                String json = objectMapper.writeValueAsString(body);
                Request req = baseRequest(url).post(RequestBody.create(json, JSON)).build();
                try (Response resp = okHttpClient.newCall(req).execute()) {
                    if (resp.code() == 404) {
                        return Map.of();
                    }
                    if (!resp.isSuccessful()) {
                        throw new BusinessException(502, "批量读取 Qdrant 已有向量失败: HTTP " + resp.code() + " - " + readBodyQuietly(resp));
                    }
                    String raw = readBodyQuietly(resp);
                    JsonNode root = objectMapper.readTree(raw);
                    JsonNode arr = root.path("result");
                    if (arr.isArray()) {
                        for (JsonNode item : arr) {
                            String id = item.path("id").asText("");
                            JsonNode vecNode = item.path("vector");
                            if (!id.isBlank() && vecNode.isArray() && !vecNode.isEmpty()) {
                                float[] vec = new float[vecNode.size()];
                                for (int i = 0; i < vecNode.size(); i++) {
                                    vec[i] = (float) vecNode.get(i).asDouble(0.0d);
                                }
                                result.put(id, vec);
                            }
                        }
                    }
                }
            } catch (BusinessException ex) {
                throw ex;
            } catch (IOException ex) {
                throw new BusinessException(502, "批量读取 Qdrant 已有向量网络异常: " + ex.getMessage());
            }
        }
        return result;
    }

    /**
     * 按点位 UUID 批量删除过期向量（用于同一 Commit 强制重建时清理已移除的旧切片）。
     *
     * @param pointIds 待删除点位 ID 列表
     */
    public void deleteByPointIds(List<String> pointIds) {
        if (pointIds == null || pointIds.isEmpty()) {
            return;
        }
        String collection = aiProperties.getQdrant().getCollection();
        String url = buildUrl("/collections/" + collection + "/points/delete?wait=true");
        for (int start = 0; start < pointIds.size(); start += DELETE_ID_BATCH_SIZE) {
            List<String> batch = pointIds.subList(start, Math.min(pointIds.size(), start + DELETE_ID_BATCH_SIZE));
            executeJsonRequest("POST", url, Map.of("points", batch), "按 PointId 清理过期向量失败");
        }
    }

    private List<QdrantSearchHit> parseSearchHits(String rawJson, Long expectedRepoId, String expectedCommitSha)
            throws IOException {
        if (rawJson == null || rawJson.isBlank()) {
            return List.of();
        }
        JsonNode root = objectMapper.readTree(rawJson);
        JsonNode resultArray = root.path("result");
        if (!resultArray.isArray()) {
            return List.of();
        }
        List<QdrantSearchHit> hits = new ArrayList<>(resultArray.size());
        for (JsonNode item : resultArray) {
            JsonNode payload = item.path("payload");
            long hitRepoId = payload.path("repoId").asLong(-1L);
            String hitCommitSha = payload.path("commitSha").asText("");
            // 防御性二次隔离校验：即便上游响应异常，也严禁泄漏非目标仓库或非目标 Commit 片段
            if (!expectedRepoId.equals(hitRepoId) || !expectedCommitSha.equals(hitCommitSha)) {
                log.warn("检测到 Qdrant 返回越界隔离数据，已丢弃: expected=({}/{}), actual=({}/{})",
                        expectedRepoId, expectedCommitSha, hitRepoId, hitCommitSha);
                continue;
            }
            hits.add(new QdrantSearchHit(
                    item.path("id").asText(""),
                    item.path("score").asDouble(0.0d),
                    hitRepoId,
                    payload.path("repoKey").asText(""),
                    hitCommitSha,
                    payload.path("filePath").asText(""),
                    payload.path("language").asText(""),
                    payload.path("symbolType").asText(""),
                    payload.path("symbolName").asText(""),
                    payload.path("qualifiedName").asText(""),
                    payload.path("signature").asText(""),
                    readStringList(payload.path("annotations")),
                    readStringList(payload.path("calledSymbols")),
                    payload.path("startLine").asInt(1),
                    payload.path("endLine").asInt(1),
                    payload.path("content").asText("")
            ));
        }
        return hits;
    }

    private List<String> readStringList(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            return List.of();
        }
        List<String> list = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            String text = item.asText("");
            if (!text.isBlank()) {
                list.add(text);
            }
        }
        return list;
    }

    private void createCollection(String collection, int vectorSize) {
        String url = buildUrl("/collections/" + collection);
        Map<String, Object> body = Map.of(
                "vectors", Map.of(
                        "size", vectorSize,
                        "distance", "Cosine"
                )
        );
        executeJsonRequest("PUT", url, body, "创建 Qdrant 集合失败");
        log.info("已自动创建 Qdrant 集合: collection={}, vectorSize={}, distance=Cosine", collection, vectorSize);
    }

    private void createPayloadIndex(String collection, String fieldName, String fieldSchema) {
        String url = buildUrl("/collections/" + collection + "/index?wait=true");
        Map<String, Object> body = Map.of(
                "field_name", fieldName,
                "field_schema", fieldSchema
        );
        executeJsonRequest("PUT", url, body, "创建 Qdrant Payload Index 失败(" + fieldName + ")");
    }

    private void verifyVectorDimension(Response resp, int expectedSize, String collection) {
        try {
            String raw = readBodyQuietly(resp);
            if (raw.isBlank()) {
                return;
            }
            JsonNode root = objectMapper.readTree(raw);
            JsonNode sizeNode = root.path("result").path("config").path("params").path("vectors").path("size");
            if (sizeNode.isInt() && sizeNode.asInt() != expectedSize) {
                throw new BusinessException(500, "Qdrant 集合 " + collection + " 现有向量维度(" + sizeNode.asInt()
                        + ")与当前模型维度(" + expectedSize + ")不匹配");
            }
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            log.debug("解析 Qdrant 集合维度元信息失败，跳过维度比对: {}", ex.getMessage());
        }
    }

    private void executeJsonRequest(String method, String url, Object bodyObj, String errorPrefix) {
        try {
            String json = objectMapper.writeValueAsString(bodyObj);
            RequestBody requestBody = RequestBody.create(json, JSON);
            Request.Builder builder = baseRequest(url);
            if ("PUT".equalsIgnoreCase(method)) {
                builder.put(requestBody);
            } else {
                builder.post(requestBody);
            }
            try (Response resp = okHttpClient.newCall(builder.build()).execute()) {
                if (!resp.isSuccessful()) {
                    throw new BusinessException(502, errorPrefix + ": HTTP " + resp.code() + " - " + readBodyQuietly(resp));
                }
            }
        } catch (BusinessException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new BusinessException(502, errorPrefix + ": " + ex.getMessage());
        }
    }

    private Request.Builder baseRequest(String url) {
        Request.Builder builder = new Request.Builder().url(url);
        String apiKey = aiProperties.getQdrant().getApiKey();
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header("api-key", apiKey.trim());
        }
        return builder;
    }

    private String buildUrl(String path) {
        String base = aiProperties.getQdrant().getUrl();
        if (base == null || base.isBlank()) {
            base = "http://127.0.0.1:6335";
        }
        String normalized = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        return normalized + path;
    }

    private String readBodyQuietly(Response resp) {
        try {
            return resp.body() != null ? resp.body().string() : "";
        } catch (IOException ex) {
            return "";
        }
    }

    private String truncateContent(String content) {
        if (content == null) {
            return "";
        }
        return content.length() <= MAX_PAYLOAD_CONTENT_CHARS
                ? content
                : content.substring(0, MAX_PAYLOAD_CONTENT_CHARS);
    }
}

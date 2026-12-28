package com.codepulse.service.retrieval;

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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 硅基流动 Rerank 精排服务（默认 {@code BAAI/bge-reranker-v2-m3}）。
 * <p>
 * 遵循 Fail-Closed 懒校验与有限重试原则：未配置 {@code SILICONFLOW_API_KEY} 时返回 503；
 * 对 RRF 融合后的候选切片执行语义精排并回填 {@code rerankScore}，为低分短路拒答提供置信度依据。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SiliconFlowRerankService {

    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final int MAX_ATTEMPTS = 3;

    private final AiProperties aiProperties;
    private final OkHttpClient okHttpClient;
    private final ObjectMapper objectMapper;

    /**
     * 对 RRF 融合候选切片调用硅基流动 Rerank 接口进行精排。
     *
     * @param query      用户提问文本
     * @param candidates RRF 融合后的候选切片列表
     * @param topN       精排后保留的最大条数
     * @return 按 {@code rerankScore} 降序排列的精排候选列表
     */
    public List<RetrievedCodeCandidate> rerank(String query,
                                               List<RetrievedCodeCandidate> candidates,
                                               int topN) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        String apiKey = aiProperties.getSiliconflow().getApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            throw new BusinessException(503, "未配置硅基流动 SILICONFLOW_API_KEY，无法执行 Rerank 精排");
        }
        int safeTopN = Math.max(1, Math.min(candidates.size(), topN));
        int maxDocChars = Math.max(512, aiProperties.getRetrieval().getRerankMaxDocChars());

        List<String> documents = new ArrayList<>(candidates.size());
        for (RetrievedCodeCandidate candidate : candidates) {
            documents.add(candidate.buildRerankDocument(maxDocChars));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", aiProperties.getSiliconflow().getRerankModel());
        body.put("query", query);
        body.put("documents", documents);
        body.put("top_n", safeTopN);
        body.put("return_documents", false);

        String endpoint = resolveRerankEndpoint();
        String rawResponse = executeWithRetry(endpoint, apiKey.trim(), body);
        return parseRerankResults(rawResponse, candidates, safeTopN);
    }

    private String resolveRerankEndpoint() {
        String explicit = aiProperties.getRetrieval().getRerankEndpoint();
        if (explicit != null && !explicit.isBlank()) {
            return explicit.trim();
        }
        String baseUrl = aiProperties.getSiliconflow().getBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) {
            baseUrl = "https://api.siliconflow.cn/v1";
        }
        String normalized = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        return normalized + "/rerank";
    }

    private String executeWithRetry(String endpoint, String apiKey, Map<String, Object> bodyMap) {
        RuntimeException lastError = null;
        String jsonPayload;
        try {
            jsonPayload = objectMapper.writeValueAsString(bodyMap);
        } catch (IOException ex) {
            throw new BusinessException(500, "序列化 Rerank 请求体失败: " + ex.getMessage());
        }

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            Request request = new Request.Builder()
                    .url(endpoint)
                    .header("Authorization", "Bearer " + apiKey)
                    .post(RequestBody.create(jsonPayload, JSON))
                    .build();
            try (Response resp = okHttpClient.newCall(request).execute()) {
                String respBody = resp.body() != null ? resp.body().string() : "";
                if (resp.isSuccessful()) {
                    return respBody;
                }
                if (resp.code() == 401 || resp.code() == 403) {
                    throw new BusinessException(503, "硅基流动 Rerank 鉴权失败（HTTP " + resp.code() + "），请检查 SILICONFLOW_API_KEY");
                }
                if (resp.code() >= 400 && resp.code() < 500 && resp.code() != 429) {
                    throw new BusinessException(502, "调用硅基流动 Rerank 参数异常: HTTP " + resp.code() + " - " + truncate(respBody, 240));
                }
                lastError = new BusinessException(502, "调用硅基流动 Rerank 失败: HTTP " + resp.code() + " - " + truncate(respBody, 240));
                log.warn("硅基流动 Rerank 瞬态失败 (attempt {}/{}): HTTP {}", attempt, MAX_ATTEMPTS, resp.code());
            } catch (BusinessException ex) {
                throw ex;
            } catch (IOException ex) {
                lastError = new BusinessException(502, "调用硅基流动 Rerank 网络异常: " + ex.getMessage());
                log.warn("硅基流动 Rerank 网络异常 (attempt {}/{}): {}", attempt, MAX_ATTEMPTS, ex.getMessage());
            }
            if (attempt < MAX_ATTEMPTS) {
                sleepQuietly(500L * attempt);
            }
        }
        throw lastError != null ? lastError : new BusinessException(502, "调用硅基流动 Rerank 失败");
    }

    private List<RetrievedCodeCandidate> parseRerankResults(String rawJson,
                                                            List<RetrievedCodeCandidate> candidates,
                                                            int topN) {
        try {
            JsonNode root = objectMapper.readTree(rawJson);
            JsonNode resultsNode = root.path("results");
            if (!resultsNode.isArray()) {
                throw new BusinessException(502, "硅基流动 Rerank 返回格式异常：缺少 results 数组");
            }
            List<RetrievedCodeCandidate> ranked = new ArrayList<>(resultsNode.size());
            boolean[] seen = new boolean[candidates.size()];
            for (JsonNode item : resultsNode) {
                int index = item.path("index").asInt(-1);
                if (index < 0 || index >= candidates.size() || seen[index]) {
                    continue;
                }
                seen[index] = true;
                double score = item.has("relevance_score")
                        ? item.path("relevance_score").asDouble(0.0d)
                        : item.path("score").asDouble(0.0d);
                RetrievedCodeCandidate candidate = candidates.get(index);
                candidate.setRerankScore(Math.round(score * 10000.0d) / 10000.0d);
                ranked.add(candidate);
            }
            ranked.sort(Comparator
                    .comparing(RetrievedCodeCandidate::getRerankScore, Comparator.nullsLast(Comparator.reverseOrder()))
                    .thenComparing(RetrievedCodeCandidate::getRrfScore, Comparator.reverseOrder()));
            return ranked.size() > topN ? new ArrayList<>(ranked.subList(0, topN)) : ranked;
        } catch (BusinessException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new BusinessException(502, "解析硅基流动 Rerank 响应失败: " + ex.getMessage());
        }
    }

    private String truncate(String raw, int maxLen) {
        if (raw == null) {
            return "";
        }
        return raw.length() <= maxLen ? raw : raw.substring(0, maxLen);
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}

package com.codepulse.service.vector;

import com.codepulse.config.AiProperties;
import com.codepulse.exception.BusinessException;
import com.codepulse.service.security.AiConcurrencyGuard;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.openai.OpenAiEmbeddingModel;
import dev.langchain4j.model.output.Response;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

/**
 * 基于 LangChain4j（硅基流动 OpenAI 兼容协议）的代码切片批量向量化服务。
 * <p>
 * 遵循懒加载与 Fail-Closed 原则：API Key 未配置时不阻断应用启动，实际调用向量化时友好返回 503；
 * 内置小批量切分与瞬态异常指数退避重试，避免大仓库索引触发上游限流或单次批次超限。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EmbeddingService {

    private static final int MAX_ATTEMPTS = 3;

    /**
     * AI 网关配置属性（构造器注入）。
     */
    private final AiProperties aiProperties;

    /**
     * 上游 AI 并发信号量守卫（隔离离线向量化与在线问答通道）。
     */
    private final AiConcurrencyGuard concurrencyGuard;

    private volatile EmbeddingModel cachedModel;
    private volatile String cachedFingerprint;

    /**
     * 对单条自然语言查询或代码问题执行向量化（用于 M2 语义检索）。
     *
     * @param query 用户提问或查询文本
     * @return 对应浮点向量数组
     */
    public float[] embedQuery(String query) {
        if (query == null || query.isBlank()) {
            throw new BusinessException(400, "检索问题文本不能为空");
        }
        List<float[]> results = embedTexts(List.of(query.trim()), null);
        if (results.isEmpty()) {
            throw new BusinessException(502, "向量化查询文本返回空结果");
        }
        return results.get(0);
    }

    /**
     * 对一组代码切片文本执行分批向量化，并在每批完成后回调已完成条数以便推送 SSE 进度。
     *
     * @param texts            待向量化文本列表
     * @param progressCallback 每批完成后的累计完成数回调（可为 {@code null}）
     * @return 与输入一一对应的浮点向量数组列表
     */
    public List<float[]> embedTexts(List<String> texts, IntConsumer progressCallback) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        EmbeddingModel model = getOrCreateModel();
        int batchSize = Math.max(1, Math.min(64, aiProperties.getSiliconflow().getEmbeddingBatchSize()));
        int maxChars = Math.max(512, aiProperties.getSiliconflow().getEmbeddingMaxChars());

        List<float[]> vectors = new ArrayList<>(texts.size());
        int total = texts.size();
        for (int start = 0; start < total; start += batchSize) {
            int end = Math.min(total, start + batchSize);
            List<TextSegment> batch = new ArrayList<>(end - start);
            for (int i = start; i < end; i++) {
                String raw = texts.get(i);
                String safeText = (raw == null || raw.isBlank()) ? " " : raw;
                if (safeText.length() > maxChars) {
                    safeText = safeText.substring(0, maxChars);
                }
                batch.add(TextSegment.from(safeText));
            }

            List<Embedding> embeddings = embedBatchWithRetry(model, batch);
            if (embeddings.size() != batch.size()) {
                throw new BusinessException(502, "向量化接口返回数量与输入不一致: expected=" + batch.size() + ", actual=" + embeddings.size());
            }
            for (Embedding embedding : embeddings) {
                vectors.add(embedding.vector());
            }
            if (progressCallback != null) {
                progressCallback.accept(vectors.size());
            }
        }
        return vectors;
    }

    private List<Embedding> embedBatchWithRetry(EmbeddingModel model, List<TextSegment> batch) {
        try (AiConcurrencyGuard.Permit ignored = concurrencyGuard.acquireEmbeddingPermit()) {
            RuntimeException lastError = null;
            for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
                try {
                    Response<List<Embedding>> response = model.embedAll(batch);
                    if (response == null || response.content() == null) {
                        throw new IllegalStateException("Embedding 响应体为空");
                    }
                    return response.content();
                } catch (RuntimeException ex) {
                    lastError = ex;
                    log.warn("Embedding 批次请求失败 (attempt {}/{}): {}", attempt, MAX_ATTEMPTS, ex.getMessage());
                    if (attempt < MAX_ATTEMPTS) {
                        sleepQuietly(800L * attempt);
                    }
                }
            }
            throw new BusinessException(502, "调用硅基流动 Embedding 接口失败: "
                    + (lastError != null && lastError.getMessage() != null ? lastError.getMessage() : "未知网络错误"));
        }
    }

    private EmbeddingModel getOrCreateModel() {
        AiProperties.SiliconFlow sf = aiProperties.getSiliconflow();
        String apiKey = sf.getApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            throw new BusinessException(503, "未配置硅基流动 SILICONFLOW_API_KEY，无法执行代码向量化");
        }
        String fingerprint = sf.getBaseUrl() + "|" + sf.getEmbeddingModel() + "|" + sf.getTimeoutSeconds() + "|" + apiKey.hashCode();
        if (cachedModel != null && fingerprint.equals(cachedFingerprint)) {
            return cachedModel;
        }
        synchronized (this) {
            if (cachedModel != null && fingerprint.equals(cachedFingerprint)) {
                return cachedModel;
            }
            cachedModel = OpenAiEmbeddingModel.builder()
                    .baseUrl(sf.getBaseUrl())
                    .apiKey(apiKey.trim())
                    .modelName(sf.getEmbeddingModel())
                    .timeout(Duration.ofSeconds(Math.max(15L, sf.getTimeoutSeconds())))
                    .maxRetries(1)
                    .build();
            cachedFingerprint = fingerprint;
            return cachedModel;
        }
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}

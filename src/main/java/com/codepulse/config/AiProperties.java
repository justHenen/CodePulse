package com.codepulse.config;

import lombok.Data;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * AI 大模型网关（含可选独立 Chat 网关与硅基流动 OpenAI 兼容协议）与 Qdrant 向量数据库配置属性载体。
 */
@Data
@Component
@ConfigurationProperties(prefix = "ai")
public class AiProperties {

    /**
     * 可选独立 Chat 网关配置节（仅作用于同步问答、流式 SSE 与 PR Tool Calling；
     * 需 {@code baseUrl} 与 {@code apiKey} 成对配置生效，不影响 Embedding、Rerank 与 Qdrant）。
     */
    private Llm llm = new Llm();

    /**
     * 硅基流动网关配置节。
     */
    private SiliconFlow siliconflow = new SiliconFlow();

    /**
     * Qdrant 向量数据库配置节。
     */
    private Qdrant qdrant = new Qdrant();

    /**
     * 混合检索、RRF 融合、Rerank 精排与低分短路拒答配置节。
     */
    private Retrieval retrieval = new Retrieval();

    /**
     * 可选独立 Chat 网关连接配置（与 {@link SiliconFlow} 隔离，仅用于对话推理）。
     */
    @Data
    public static class Llm {

        /**
         * 独立 Chat 网关 OpenAI 兼容协议基础地址（留空且 {@link #apiKey} 同时留空时回退至硅基流动网关）。
         */
        private String baseUrl = "";

        /**
         * 独立 Chat 网关 API Key（须与 {@link #baseUrl} 成对配置；排除出 {@code toString()} 以防密钥泄漏）。
         */
        @ToString.Exclude
        private String apiKey = "";
    }

    /**
     * 硅基流动模型与向量化配置。
     */
    @Data
    public static class SiliconFlow {

        /**
         * 硅基流动 API Key（留空时不阻断应用启动，实际调用模型时友好返回 503；排除出 {@code toString()} 以防密钥泄漏）。
         */
        @ToString.Exclude
        private String apiKey = "";

        /**
         * OpenAI 协议兼容接口地址。
         */
        private String baseUrl = "https://api.siliconflow.cn/v1";

        /**
         * 主推理模型（用于架构问答与 PR 四维度深度审查，默认采用支持并行 Tool Calling 的 DeepSeek-V4.1-Flash）。
         */
        private String chatModel = "deepseek-ai/DeepSeek-V4.1-Flash";

        /**
         * 代码与文本向量化模型。
         */
        private String embeddingModel = "BAAI/bge-m3";

        /**
         * 混合检索精排重排模型。
         */
        private String rerankModel = "BAAI/bge-reranker-v2-m3";

        /**
         * 模型单次请求超时时间（秒）。
         */
        private long timeoutSeconds = 120L;

        /**
         * 单次 Embedding 批量请求的切片条数上限（兼顾吞吐与上游批次限制）。
         */
        private int embeddingBatchSize = 16;

        /**
         * 送入 Embedding 接口的单条切片文本最大字符数（防超长代码触发 token 截断报错）。
         */
        private int embeddingMaxChars = 4000;

        /**
         * 是否从响应中解析混合思考模型的思维链字段（如 {@code reasoning_content}）。
         * <p>
         * 对非思考模型无副作用；对 DeepSeek-V4.1-Flash 等思考模型开启后可在多轮 Tool Calling 中保留推理上下文。
         */
        private boolean returnThinking = true;

        /**
         * 多轮对话与 Tool Calling 续传时，是否将上一轮 {@code AiMessage.thinking()} 回传为 {@code reasoning_content}。
         * <p>
         * DeepSeek 思考模式下的多轮工具调用要求必须原样回传思维链字段，否则上游接口会返回 HTTP 400。
         */
        private boolean sendThinking = true;

        /**
         * 可选透传给硅基流动的 {@code enable_thinking} 开关（{@code null} 表示不额外注入，沿用上游模型默认行为）。
         */
        private Boolean enableThinking;

        /**
         * 可选透传给硅基流动的 {@code thinking_budget} 思考 Token 上限（{@code null} 或 {@code <= 0} 时不注入）。
         */
        private Integer thinkingBudget;

        /**
         * 流式架构问答（SSE）场景可选透传的 {@code enable_thinking} 开关（默认 {@code false} 关闭思考链，
         * 以避免首字输出前长时间白屏、降低 TTFT；留空时回退至 {@link #enableThinking}）。
         */
        private Boolean streamEnableThinking = Boolean.FALSE;
    }

    /**
     * Qdrant HTTP REST 连接配置。
     */
    @Data
    public static class Qdrant {

        /**
         * Qdrant HTTP REST 基础地址。
         */
        private String url = "http://127.0.0.1:6335";

        /**
         * Qdrant 请求头 {@code api-key} 鉴权密钥（排除出 {@code toString()} 以防密钥泄漏）。
         */
        @ToString.Exclude
        private String apiKey = "";

        /**
         * 默认代码切片向量集合名。
         */
        private String collection = "codepulse_code_chunks";
    }

    /**
     * 混合检索、重排与架构问答阈值配置。
     */
    @Data
    public static class Retrieval {

        /**
         * Qdrant 语义向量单路召回条数上限。
         */
        private int vectorTopK = 20;

        /**
         * 精确符号与 BM25 关键词单路召回条数上限。
         */
        private int keywordTopK = 20;

        /**
         * RRF（Reciprocal Rank Fusion）平滑常数 k（经典取值 60）。
         */
        private int rrfK = 60;

        /**
         * RRF 融合后送入 Rerank 精排模型的候选条数上限。
         */
        private int rerankCandidateLimit = 15;

        /**
         * Rerank 后最终传入大模型的 Top-K 证据条数。
         */
        private int finalTopK = 6;

        /**
         * 低分阈值短路拒答红线（Rerank 信号）：跨语种代码检索场景下 {@code bge-reranker-v2-m3} 绝对 Sigmoid 分偏低，
         * 需与 {@link #minVectorScore} 联合判定，二者同时低于阈值时直接短路拒答且不调用 LLM。
         */
        private double minRerankScore = 0.05d;

        /**
         * 低分阈值短路拒答兜底红线（{@code BAAI/bge-m3} 向量余弦相似度信号）：用于补偿跨语种代码场景下 Rerank Sigmoid 分值压缩。
         */
        private double minVectorScore = 0.40d;

        /**
         * 可选显式 Rerank 接口地址（留空时自动基于 {@code siliconflow.baseUrl + "/rerank"} 推导）。
         */
        private String rerankEndpoint = "";

        /**
         * 单条候选文档送入 Rerank 模型的最大字符数。
         */
        private int rerankMaxDocChars = 2500;

        /**
         * 单条证据代码片段送入大模型上下文的最大字符数。
         */
        private int llmContextMaxChars = 3500;
    }
}

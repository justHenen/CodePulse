package com.codepulse.service.eval.retrieval;

import com.codepulse.config.AiProperties;
import com.codepulse.config.CodePulseProperties;

import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 1C 真实 RAG 检索消融评测运行配置、安全守卫与脱敏工具。
 * <p>
 * 强制约束：
 * <ul>
 *     <li>只从进程环境变量读取 {@code SILICONFLOW_API_KEY} 与 {@code CODEPULSE_EVAL_DB_PASSWORD}，绝不读取 {@code .env} 或任何密钥文件；</li>
 *     <li>固定硅基流动网关为 {@value #FIXED_SILICONFLOW_BASE_URL}，仅放行免费标准模型 {@value #ALLOWED_EMBEDDING_MODEL} 与
 *         {@value #ALLOWED_RERANK_MODEL}，严禁 {@code Pro/} 或任何 Chat 对话模型；</li>
 *     <li>Qdrant 同集合 {@value #DEFAULT_QDRANT_COLLECTION} 内，AST 索引使用逻辑 {@code repoId}（与 MySQL 符号表一致以供 RRF 融合），
 *         通用行窗索引使用独立存储 {@code repoId = logicalRepoId + 100000} 与真实 {@code commitSha} 隔离。</li>
 * </ul>
 */
public final class RetrievalLiveEvalConfig {

    /**
     * 固定硅基流动 API 基础地址（防密钥向非预期端点泄漏）。
     */
    public static final String FIXED_SILICONFLOW_BASE_URL = "https://api.siliconflow.cn/v1";

    /**
     * 唯一允许的免费标准 Embedding 模型标识。
     */
    public static final String ALLOWED_EMBEDDING_MODEL = "BAAI/bge-m3";

    /**
     * 唯一允许的免费标准 Rerank 模型标识。
     */
    public static final String ALLOWED_RERANK_MODEL = "BAAI/bge-reranker-v2-m3";

    /**
     * 默认本地隔离评测 MySQL 连接串（库名 {@code cp_eval_1c}，端口 {@code 13308}）。
     */
    public static final String DEFAULT_MYSQL_URL =
            "jdbc:mysql://127.0.0.1:13308/cp_eval_1c?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true";

    /**
     * 默认本地隔离评测 MySQL 用户名。
     */
    public static final String DEFAULT_MYSQL_USER = "cp_eval";

    /**
     * 默认本地隔离评测 Qdrant HTTP 地址（端口 {@code 16335}）。
     */
    public static final String DEFAULT_QDRANT_URL = "http://127.0.0.1:16335";

    /**
     * 默认本地隔离评测 Qdrant 集合名。
     */
    public static final String DEFAULT_QDRANT_COLLECTION = "cp_eval_1c";

    /**
     * 默认 1C 输出、向量缓存与检查点根目录。
     */
    public static final Path DEFAULT_OUTPUT_DIR = Path.of("target/eval-retrieval/live");

    /**
     * 通用行窗索引（A 组）在 Qdrant 同集合内与 AST 索引区分的独立 {@code repoId} 偏移量。
     */
    public static final long GENERIC_STORAGE_REPO_ID_OFFSET = 100_000L;

    /**
     * 环境变量名称常量（仅从进程环境读取，不读文件）。
     */
    public static final String ENV_SILICONFLOW_API_KEY = "SILICONFLOW_API_KEY";
    public static final String ENV_DB_PASSWORD = "CODEPULSE_EVAL_DB_PASSWORD";
    public static final String ENV_QDRANT_API_KEY = "CODEPULSE_EVAL_QDRANT_API_KEY";

    /**
     * 可选运行系统属性常量。
     */
    public static final String PROP_MYSQL_URL = "codepulse.retrieval.eval.mysqlUrl";
    public static final String PROP_MYSQL_USER = "codepulse.retrieval.eval.mysqlUser";
    public static final String PROP_QDRANT_URL = "codepulse.retrieval.eval.qdrantUrl";
    public static final String PROP_QDRANT_COLLECTION = "codepulse.retrieval.eval.qdrantCollection";
    public static final String PROP_OUTPUT_DIR = "codepulse.retrieval.eval.outputDir";
    public static final String PROP_EMBED_CONCURRENCY = "codepulse.retrieval.eval.embedConcurrency";
    public static final String PROP_EMBED_MAX_RETRIES = "codepulse.retrieval.eval.embedMaxRetries";
    public static final String PROP_EMBED_BASE_BACKOFF_MS = "codepulse.retrieval.eval.embedBaseBackoffMs";
    public static final String PROP_QUERY_MAX_RETRIES = "codepulse.retrieval.eval.queryMaxRetries";
    public static final String PROP_FORCE_REBUILD_INDEX = "codepulse.retrieval.eval.forceRebuildIndex";
    public static final String PROP_RESUME = "codepulse.retrieval.eval.resume";
    public static final String PROP_FORCE_RERUN_QUERIES = "codepulse.retrieval.eval.forceRerunQueries";
    public static final String PROP_SILICONFLOW_BASE_URL = "codepulse.retrieval.eval.siliconflowBaseUrl";
    public static final String PROP_EMBEDDING_MODEL = "codepulse.retrieval.eval.embeddingModel";
    public static final String PROP_RERANK_MODEL = "codepulse.retrieval.eval.rerankModel";

    private static final Set<String> ALLOWED_MODELS = Set.of(ALLOWED_EMBEDDING_MODEL, ALLOWED_RERANK_MODEL);
    private static final Pattern AUTHORIZATION_HEADER_PATTERN = Pattern.compile("(?i)Authorization\\s*[:=]\\s*[^\\r\\n,;]+");
    private static final Pattern BEARER_PATTERN = Pattern.compile("(?i)Bearer\\s+[A-Za-z0-9._\\-+/=]+");
    private static final Pattern SK_TOKEN_PATTERN = Pattern.compile("\\bsk-[A-Za-z0-9._\\-]{8,}\\b");
    private static final Pattern PASSWORD_KV_PATTERN = Pattern.compile("(?i)(password|passwd|pwd|api[-_]?key)\\s*[:=]\\s*[^\\s,;\"'&]+");

    private final String siliconFlowBaseUrl;
    private final String siliconFlowApiKey;
    private final String embeddingModel;
    private final String rerankModel;
    private final String mysqlUrl;
    private final String mysqlUser;
    private final String mysqlPassword;
    private final String qdrantUrl;
    private final String qdrantApiKey;
    private final String qdrantCollection;
    private final Path outputDir;
    private final int embedConcurrency;
    private final int embedMaxRetries;
    private final long embedBaseBackoffMs;
    private final int queryMaxRetries;
    private final boolean forceRebuildIndex;
    private final boolean resumeEnabled;
    private final boolean forceRerunQueries;

    private RetrievalLiveEvalConfig(String siliconFlowBaseUrl,
                                    String siliconFlowApiKey,
                                    String embeddingModel,
                                    String rerankModel,
                                    String mysqlUrl,
                                    String mysqlUser,
                                    String mysqlPassword,
                                    String qdrantUrl,
                                    String qdrantApiKey,
                                    String qdrantCollection,
                                    Path outputDir,
                                    int embedConcurrency,
                                    int embedMaxRetries,
                                    long embedBaseBackoffMs,
                                    int queryMaxRetries,
                                    boolean forceRebuildIndex,
                                    boolean resumeEnabled,
                                    boolean forceRerunQueries) {
        this.siliconFlowBaseUrl = siliconFlowBaseUrl;
        this.siliconFlowApiKey = siliconFlowApiKey;
        this.embeddingModel = embeddingModel;
        this.rerankModel = rerankModel;
        this.mysqlUrl = mysqlUrl;
        this.mysqlUser = mysqlUser;
        this.mysqlPassword = mysqlPassword;
        this.qdrantUrl = qdrantUrl;
        this.qdrantApiKey = qdrantApiKey;
        this.qdrantCollection = qdrantCollection;
        this.outputDir = outputDir;
        this.embedConcurrency = embedConcurrency;
        this.embedMaxRetries = embedMaxRetries;
        this.embedBaseBackoffMs = embedBaseBackoffMs;
        this.queryMaxRetries = queryMaxRetries;
        this.forceRebuildIndex = forceRebuildIndex;
        this.resumeEnabled = resumeEnabled;
        this.forceRerunQueries = forceRerunQueries;
    }

    /**
     * 从当前 JVM 系统属性与进程环境变量加载 1C 真实评测配置（严格锁定硅基流动官方地址与免费模型）。
     *
     * @return 校验通过的 1C 配置对象
     */
    public static RetrievalLiveEvalConfig fromSystem() {
        return fromProviders(System::getProperty, System::getenv, false);
    }

    /**
     * 从注入的属性与环境变量提供器加载 1C 配置（便于离线单测全路径验证；生产 Live 调用固定 {@code allowLoopbackGateway=false}）。
     *
     * @param propLookup           系统属性查找器
     * @param envLookup            进程环境变量查找器（不读文件）
     * @param allowLoopbackGateway 是否允许本机回环 HTTP 桩地址（仅离线自测使用）
     * @return 校验通过的 1C 配置对象
     */
    static RetrievalLiveEvalConfig fromProviders(Function<String, String> propLookup,
                                                 Function<String, String> envLookup,
                                                 boolean allowLoopbackGateway) {
        Objects.requireNonNull(propLookup, "propLookup 不能为空");
        Objects.requireNonNull(envLookup, "envLookup 不能为空");

        String apiKey = trimToEmpty(envLookup.apply(ENV_SILICONFLOW_API_KEY));
        if (apiKey.isEmpty()) {
            throw new IllegalStateException("缺少进程环境变量 " + ENV_SILICONFLOW_API_KEY
                    + "，1C 真实评测采用 Fail-Closed 策略且不读取 .env 文件");
        }
        String dbPassword = trimToEmpty(envLookup.apply(ENV_DB_PASSWORD));
        if (dbPassword.isEmpty()) {
            throw new IllegalStateException("缺少进程环境变量 " + ENV_DB_PASSWORD
                    + "，请为隔离评测 MySQL 用户注入数据库密码环境变量");
        }
        String qdrantApiKey = trimToEmpty(envLookup.apply(ENV_QDRANT_API_KEY));

        String baseUrl = defaultIfBlank(propLookup.apply(PROP_SILICONFLOW_BASE_URL), FIXED_SILICONFLOW_BASE_URL);
        validateBaseUrl(baseUrl, allowLoopbackGateway);

        String embeddingModel = defaultIfBlank(propLookup.apply(PROP_EMBEDDING_MODEL), ALLOWED_EMBEDDING_MODEL);
        String rerankModel = defaultIfBlank(propLookup.apply(PROP_RERANK_MODEL), ALLOWED_RERANK_MODEL);
        validateAllowedFreeModels(embeddingModel, rerankModel);

        String mysqlUrl = defaultIfBlank(propLookup.apply(PROP_MYSQL_URL), DEFAULT_MYSQL_URL);
        if (!mysqlUrl.startsWith("jdbc:mysql://")) {
            throw new IllegalArgumentException("1C MySQL 连接串必须以 jdbc:mysql:// 开头");
        }
        String mysqlUser = defaultIfBlank(propLookup.apply(PROP_MYSQL_USER), DEFAULT_MYSQL_USER);

        String qdrantUrl = defaultIfBlank(propLookup.apply(PROP_QDRANT_URL), DEFAULT_QDRANT_URL);
        if (!(qdrantUrl.startsWith("http://") || qdrantUrl.startsWith("https://"))) {
            throw new IllegalArgumentException("1C Qdrant 地址必须以 http:// 或 https:// 开头");
        }
        String qdrantCollection = defaultIfBlank(propLookup.apply(PROP_QDRANT_COLLECTION), DEFAULT_QDRANT_COLLECTION);

        Path outputDir = Path.of(defaultIfBlank(propLookup.apply(PROP_OUTPUT_DIR), DEFAULT_OUTPUT_DIR.toString()));
        int embedConcurrency = clampInt(parseIntOrDefault(propLookup.apply(PROP_EMBED_CONCURRENCY), 2), 1, 4);
        int embedMaxRetries = clampInt(parseIntOrDefault(propLookup.apply(PROP_EMBED_MAX_RETRIES), 5), 1, 8);
        long embedBaseBackoffMs = clampLong(parseLongOrDefault(propLookup.apply(PROP_EMBED_BASE_BACKOFF_MS), 2000L), 50L, 30_000L);
        int queryMaxRetries = clampInt(parseIntOrDefault(propLookup.apply(PROP_QUERY_MAX_RETRIES), 3), 1, 6);

        boolean forceRebuildIndex = parseBooleanOrDefault(propLookup.apply(PROP_FORCE_REBUILD_INDEX), false);
        boolean resumeEnabled = parseBooleanOrDefault(propLookup.apply(PROP_RESUME), true);
        boolean forceRerunQueries = parseBooleanOrDefault(propLookup.apply(PROP_FORCE_RERUN_QUERIES), false);

        return new RetrievalLiveEvalConfig(
                stripTrailingSlash(baseUrl),
                apiKey,
                embeddingModel,
                rerankModel,
                mysqlUrl,
                mysqlUser,
                dbPassword,
                stripTrailingSlash(qdrantUrl),
                qdrantApiKey,
                qdrantCollection,
                outputDir,
                embedConcurrency,
                embedMaxRetries,
                embedBaseBackoffMs,
                queryMaxRetries,
                forceRebuildIndex,
                resumeEnabled,
                forceRerunQueries
        );
    }

    /**
     * 计算指定切片策略在 Qdrant 同集合内使用的独立存储 {@code repoId}。
     * <p>
     * Java AST 索引直接使用逻辑 {@code repoId}（与 MySQL {@code cp_code_symbol.repo_id} 一致，保证 D/E 组 RRF 融合与计分一致）；
     * 通用行窗索引使用 {@code logicalRepoId + 100000}，避免同集合内与 AST 切片混淆。
     *
     * @param logicalRepoId 评测集中的逻辑仓库 ID（如 1001/1002/1003）
     * @param strategy      切片策略
     * @return Qdrant 实际存储与检索用的隔离 {@code repoId}
     */
    public static long storageRepoIdFor(long logicalRepoId, RetrievalAblationGroup.ChunkingStrategy strategy) {
        Objects.requireNonNull(strategy, "strategy 不能为空");
        return strategy == RetrievalAblationGroup.ChunkingStrategy.GENERIC_LINE_80_15
                ? logicalRepoId + GENERIC_STORAGE_REPO_ID_OFFSET
                : logicalRepoId;
    }

    /**
     * 构建专用于 1C 的生产 {@link AiProperties}（禁用独立 Chat 网关与 Chat 模型，仅配置 Embedding / Rerank / Qdrant）。
     */
    public AiProperties toAiProperties() {
        AiProperties props = new AiProperties();
        // 明确清空 Chat 配置，防止任何代码误触聊天接口
        props.getLlm().setBaseUrl("");
        props.getLlm().setApiKey("");

        props.getSiliconflow().setBaseUrl(siliconFlowBaseUrl);
        props.getSiliconflow().setApiKey(siliconFlowApiKey);
        props.getSiliconflow().setChatModel("");
        props.getSiliconflow().setEmbeddingModel(embeddingModel);
        props.getSiliconflow().setRerankModel(rerankModel);
        props.getSiliconflow().setEmbeddingBatchSize(RealRepoDryRunExecutor.EMBEDDING_BATCH_SIZE);
        props.getSiliconflow().setEmbeddingMaxChars(RealRepoDryRunExecutor.EMBEDDING_MAX_CHARS);
        props.getSiliconflow().setTimeoutSeconds(120L);

        props.getQdrant().setUrl(qdrantUrl);
        props.getQdrant().setApiKey(qdrantApiKey);
        props.getQdrant().setCollection(qdrantCollection);

        props.getRetrieval().setVectorTopK(20);
        props.getRetrieval().setKeywordTopK(20);
        props.getRetrieval().setRrfK(60);
        props.getRetrieval().setRerankCandidateLimit(15);
        props.getRetrieval().setFinalTopK(5);
        props.getRetrieval().setRerankMaxDocChars(RealRepoDryRunExecutor.RERANK_MAX_DOC_CHARS);
        props.getRetrieval().setRerankEndpoint("");
        return props;
    }

    /**
     * 构建与并发参数对齐的 {@link CodePulseProperties}（供生产 {@code AiConcurrencyGuard} 使用）。
     */
    public CodePulseProperties toCodePulseProperties() {
        CodePulseProperties props = new CodePulseProperties();
        props.getConcurrency().setEmbeddingMaxConcurrent(embedConcurrency);
        props.getConcurrency().setEmbeddingAcquireTimeoutSeconds(120L);
        return props;
    }

    /**
     * 对任意异常消息或日志文本执行敏感信息脱敏，剥离 API Key、Bearer Token、DB 密码与认证键值对。
     *
     * @param raw 原始文本
     * @return 脱敏后的安全文本
     */
    public String sanitizeMessage(String raw) {
        return sanitizeSensitive(raw, siliconFlowApiKey, mysqlPassword, qdrantApiKey);
    }

    /**
     * 静态通用脱敏方法（用于无实例场景或单元测试）。
     *
     * @param raw     原始消息
     * @param secrets 需要精确掩码的敏感字符串列表
     * @return 脱敏后文本
     */
    public static String sanitizeSensitive(String raw, String... secrets) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String sanitized = raw;
        if (secrets != null) {
            for (String secret : secrets) {
                if (secret != null && !secret.isBlank()) {
                    sanitized = sanitized.replace(secret, "[REDACTED]");
                }
            }
        }
        sanitized = AUTHORIZATION_HEADER_PATTERN.matcher(sanitized).replaceAll("Authorization: [REDACTED]");
        sanitized = BEARER_PATTERN.matcher(sanitized).replaceAll("Bearer [REDACTED]");
        sanitized = SK_TOKEN_PATTERN.matcher(sanitized).replaceAll("sk-[REDACTED]");
        sanitized = PASSWORD_KV_PATTERN.matcher(sanitized).replaceAll("$1=[REDACTED]");
        return sanitized;
    }

    private static void validateBaseUrl(String baseUrl, boolean allowLoopbackGateway) {
        String normalized = stripTrailingSlash(baseUrl);
        if (FIXED_SILICONFLOW_BASE_URL.equals(normalized)) {
            return;
        }
        if (allowLoopbackGateway && (normalized.startsWith("http://127.0.0.1:") || normalized.startsWith("http://localhost:"))) {
            return;
        }
        throw new IllegalArgumentException("1C 仅允许固定网关 " + FIXED_SILICONFLOW_BASE_URL + "，拒绝非法网关: " + normalized);
    }

    private static void validateAllowedFreeModels(String embeddingModel, String rerankModel) {
        if (embeddingModel.startsWith("Pro/") || rerankModel.startsWith("Pro/")) {
            throw new IllegalArgumentException("1C 严禁使用 Pro 付费模型");
        }
        if (!ALLOWED_EMBEDDING_MODEL.equals(embeddingModel)) {
            throw new IllegalArgumentException("1C 仅允许免费 Embedding 模型 " + ALLOWED_EMBEDDING_MODEL + "，拒绝: " + embeddingModel);
        }
        if (!ALLOWED_RERANK_MODEL.equals(rerankModel)) {
            throw new IllegalArgumentException("1C 仅允许免费 Rerank 模型 " + ALLOWED_RERANK_MODEL + "，拒绝: " + rerankModel);
        }
        if (!ALLOWED_MODELS.contains(embeddingModel) || !ALLOWED_MODELS.contains(rerankModel)) {
            throw new IllegalArgumentException("1C 模型不在免费白名单内");
        }
    }

    private static String trimToEmpty(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static String defaultIfBlank(String raw, String fallback) {
        return (raw == null || raw.isBlank()) ? fallback : raw.trim();
    }

    private static String stripTrailingSlash(String raw) {
        return raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
    }

    private static int parseIntOrDefault(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static long parseLongOrDefault(String raw, long fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static boolean parseBooleanOrDefault(String raw, boolean fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        return Boolean.parseBoolean(raw.trim());
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static long clampLong(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    public String siliconFlowBaseUrl() {
        return siliconFlowBaseUrl;
    }

    public String siliconFlowApiKey() {
        return siliconFlowApiKey;
    }

    public String embeddingModel() {
        return embeddingModel;
    }

    public String rerankModel() {
        return rerankModel;
    }

    public String mysqlUrl() {
        return mysqlUrl;
    }

    public String mysqlUser() {
        return mysqlUser;
    }

    public String mysqlPassword() {
        return mysqlPassword;
    }

    public String qdrantUrl() {
        return qdrantUrl;
    }

    public String qdrantApiKey() {
        return qdrantApiKey;
    }

    public String qdrantCollection() {
        return qdrantCollection;
    }

    public Path outputDir() {
        return outputDir;
    }

    public Path vectorCacheDir() {
        return outputDir.resolve("vector-cache");
    }

    public Path checkpointDir() {
        return outputDir.resolve("checkpoints");
    }

    public int embedConcurrency() {
        return embedConcurrency;
    }

    public int embedMaxRetries() {
        return embedMaxRetries;
    }

    public long embedBaseBackoffMs() {
        return embedBaseBackoffMs;
    }

    public int queryMaxRetries() {
        return queryMaxRetries;
    }

    public boolean forceRebuildIndex() {
        return forceRebuildIndex;
    }

    public boolean resumeEnabled() {
        return resumeEnabled;
    }

    public boolean forceRerunQueries() {
        return forceRerunQueries;
    }

    @Override
    public String toString() {
        return "RetrievalLiveEvalConfig{"
                + "siliconFlowBaseUrl='" + siliconFlowBaseUrl + '\''
                + ", embeddingModel='" + embeddingModel + '\''
                + ", rerankModel='" + rerankModel + '\''
                + ", mysqlUrl='" + sanitizeSensitive(mysqlUrl) + '\''
                + ", mysqlUser='" + mysqlUser + '\''
                + ", qdrantUrl='" + qdrantUrl + '\''
                + ", qdrantCollection='" + qdrantCollection + '\''
                + ", outputDir=" + outputDir
                + ", embedConcurrency=" + embedConcurrency
                + ", embedMaxRetries=" + embedMaxRetries
                + ", resumeEnabled=" + resumeEnabled
                + ", forceRebuildIndex=" + forceRebuildIndex
                + ", forceRerunQueries=" + forceRerunQueries
                + '}';
    }
}

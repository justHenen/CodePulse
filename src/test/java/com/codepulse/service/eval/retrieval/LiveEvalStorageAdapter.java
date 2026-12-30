package com.codepulse.service.eval.retrieval;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.codepulse.entity.CodeSymbol;
import com.codepulse.exception.BusinessException;
import com.codepulse.mapper.CodeSymbolMapper;
import com.codepulse.service.retrieval.KeywordSymbolRetriever;
import com.codepulse.service.retrieval.RetrievedCodeCandidate;
import com.codepulse.service.retrieval.SiliconFlowRerankService;
import com.codepulse.service.vector.EmbeddingService;
import com.codepulse.service.vector.QdrantSearchHit;
import com.codepulse.service.vector.QdrantVectorService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * 1C 真实存储与外部服务适配器集合（无 Spring 上下文，纯构造器装配）。
 * <p>
 * 包含：
 * <ul>
 *     <li>{@link StandaloneMySqlSymbolRepository}：通过独立 MyBatis-Plus 装配生产 {@link CodeSymbolMapper}，
 *         仅对目标 {@code (repoId, commitSha)} 执行作用域内清理与分批入库，绝不执行 {@code DROP TABLE}；</li>
 *     <li>{@link ScopedLiveVectorAdapter}：复用生产 {@link EmbeddingService} 与 {@link QdrantVectorService}，
 *         在同集合 {@code cp_eval_1c} 内按独立 {@code storageRepoId + commitSha} 隔离通用行窗（A 组）与 AST（B/D/E 组），
 *         校验返回作用域后再映射回逻辑 {@code repoId}，且每次查询独立向量化不跨组缓存查询向量；</li>
 *     <li>{@link ResilientLiveRerankAdapter}：复用生产 {@link SiliconFlowRerankService} 并附加限速退避与错误脱敏。</li>
 * </ul>
 */
public final class LiveEvalStorageAdapter {

    private static final int MYSQL_INSERT_BATCH_SIZE = 200;

    private LiveEvalStorageAdapter() {
    }

    /**
     * 符号表读写最小接口（便于离线单测用轻量桩替换真实 MySQL，同时生产 1C 路径直连真实 {@link CodeSymbolMapper}）。
     */
    public interface SymbolRepository extends AutoCloseable {
        /**
         * 统计目标 {@code (repoId, commitSha)} 已入库的符号切片数量。
         */
        long countByRepoAndCommit(long repoId, String commitSha);

        /**
         * 按作用域可重复入库：仅清理并重写目标 {@code (repoId, commitSha)} 的符号行，绝不 {@code DROP TABLE}。
         *
         * @param repoId       逻辑仓库 ID
         * @param commitSha    目标 Commit SHA
         * @param symbols      待写入的完整符号列表
         * @param forceRebuild 是否强制重建（否则条数一致时复用）
         * @return 本次实际写入条数（复用时返回 0）
         */
        int syncRepoCommitSymbols(long repoId, String commitSha, List<CodeSymbol> symbols, boolean forceRebuild);

        /**
         * 返回用于装配生产 {@link KeywordSymbolRetriever} 的真实 {@link CodeSymbolMapper} 实例。
         */
        CodeSymbolMapper codeSymbolMapper();

        @Override
        void close();
    }

    /**
     * 无 Spring 的独立 MyBatis-Plus MySQL 符号仓储（直连本地隔离 {@code cp_eval_1c} 库与真实 {@link CodeSymbolMapper}）。
     */
    public static final class StandaloneMySqlSymbolRepository implements SymbolRepository {

        private final RetrievalLiveEvalConfig config;
        private final HikariDataSource dataSource;
        private final SqlSessionFactory sqlSessionFactory;
        private final CodeSymbolMapper threadSafeMapperProxy;

        /**
         * 根据 1C 配置初始化独立 MySQL 连接池与 MyBatis-Plus {@link CodeSymbolMapper}。
         * <p>
         * 显式将 MyBatis 一级缓存设为 {@link LocalCacheScope#STATEMENT}、关闭二级缓存，
         * 并且每次查询使用独立短生命周期 {@link SqlSession}，防止 C/D/E 重复查询导致延迟失真。
         *
         * @param config 1C 评测配置
         */
        public StandaloneMySqlSymbolRepository(RetrievalLiveEvalConfig config) {
            this.config = Objects.requireNonNull(config, "config 不能为空");
            HikariConfig hikari = new HikariConfig();
            hikari.setPoolName("cp-eval-1c-mysql");
            hikari.setJdbcUrl(config.mysqlUrl());
            hikari.setUsername(config.mysqlUser());
            hikari.setPassword(config.mysqlPassword());
            hikari.setMaximumPoolSize(4);
            hikari.setMinimumIdle(1);
            hikari.setConnectionTimeout(15_000L);
            hikari.setAutoCommit(true);
            this.dataSource = new HikariDataSource(hikari);

            MybatisConfiguration mybatisConfig = new MybatisConfiguration();
            mybatisConfig.setMapUnderscoreToCamelCase(true);
            mybatisConfig.setLocalCacheScope(LocalCacheScope.STATEMENT);
            mybatisConfig.setCacheEnabled(false);
            mybatisConfig.setEnvironment(new Environment("cp_eval_1c", new JdbcTransactionFactory(), this.dataSource));
            mybatisConfig.addMapper(CodeSymbolMapper.class);
            this.sqlSessionFactory = new MybatisSqlSessionFactoryBuilder().build(mybatisConfig);
            this.threadSafeMapperProxy = createPerCallMapperProxy(this.sqlSessionFactory, this.config);
        }

        @Override
        public long countByRepoAndCommit(long repoId, String commitSha) {
            return threadSafeMapperProxy.countByRepoAndCommit(repoId, commitSha);
        }

        @Override
        public int syncRepoCommitSymbols(long repoId, String commitSha, List<CodeSymbol> symbols, boolean forceRebuild) {
            long existing = countByRepoAndCommit(repoId, commitSha);
            if (!forceRebuild && existing == symbols.size()) {
                return 0;
            }
            try (SqlSession session = sqlSessionFactory.openSession(false)) {
                try (PreparedStatement deleteStmt = session.getConnection().prepareStatement(
                        "DELETE FROM cp_code_symbol WHERE repo_id = ? AND commit_sha = ?")) {
                    deleteStmt.setLong(1, repoId);
                    deleteStmt.setString(2, commitSha);
                    deleteStmt.executeUpdate();
                }
                CodeSymbolMapper mapper = session.getMapper(CodeSymbolMapper.class);
                for (int start = 0; start < symbols.size(); start += MYSQL_INSERT_BATCH_SIZE) {
                    int end = Math.min(symbols.size(), start + MYSQL_INSERT_BATCH_SIZE);
                    mapper.insertBatch(symbols.subList(start, end));
                }
                session.commit();
            } catch (Exception ex) {
                throw new IllegalStateException("写入隔离 MySQL cp_code_symbol 失败: repoId=" + repoId
                        + ", commit=" + shortSha(commitSha) + ", reason=" + config.sanitizeMessage(ex.getMessage()));
            }
            long verified = countByRepoAndCommit(repoId, commitSha);
            if (verified != symbols.size()) {
                throw new IllegalStateException("MySQL 符号表入库条数校验不一致: expected=" + symbols.size() + ", actual=" + verified);
            }
            return symbols.size();
        }

        @Override
        public CodeSymbolMapper codeSymbolMapper() {
            return threadSafeMapperProxy;
        }

        @Override
        public void close() {
            dataSource.close();
        }

        private static CodeSymbolMapper createPerCallMapperProxy(SqlSessionFactory factory,
                                                                 RetrievalLiveEvalConfig config) {
            return (CodeSymbolMapper) Proxy.newProxyInstance(
                    CodeSymbolMapper.class.getClassLoader(),
                    new Class<?>[]{CodeSymbolMapper.class},
                    (proxy, method, args) -> {
                        if ("toString".equals(method.getName())) {
                            return "StandaloneMyBatisCodeSymbolMapper(cp_eval_1c)";
                        }
                        try (SqlSession session = factory.openSession(true)) {
                            CodeSymbolMapper delegate = session.getMapper(CodeSymbolMapper.class);
                            return method.invoke(delegate, args);
                        } catch (InvocationTargetException ex) {
                            Throwable target = ex.getTargetException();
                            String safeMsg = config.sanitizeMessage(target != null ? target.getMessage() : ex.getMessage());
                            throw new IllegalStateException("执行 CodeSymbolMapper." + method.getName() + " 失败: " + safeMsg);
                        }
                    }
            );
        }
    }

    /**
     * 1C 真实语义向量检索适配器：在 Qdrant 同集合 {@code cp_eval_1c} 内按策略区分独立存储 {@code repoId}，
     * 强制验证返回命中归属该独立 {@code storageRepoId + commitSha} 后再映回逻辑 {@code repoId}。
     * <p>
     * 每次调用均独立调用 {@link EmbeddingService#embedQuery(String)}，严禁跨组缓存查询向量以保障各组时延公平。
     */
    public static final class ScopedLiveVectorAdapter implements RetrievalAblationPorts.VectorSearchPort {

        private final EmbeddingService embeddingService;
        private final QdrantVectorService qdrantVectorService;
        private final RetrievalLiveEvalConfig config;

        /**
         * 构造 1C 策略隔离语义向量检索适配器。
         *
         * @param embeddingService    生产向量化服务
         * @param qdrantVectorService 生产 Qdrant 向量检索服务
         * @param config              1C 配置（提供隔离 ID 映射、重试与脱敏能力）
         */
        public ScopedLiveVectorAdapter(EmbeddingService embeddingService,
                                       QdrantVectorService qdrantVectorService,
                                       RetrievalLiveEvalConfig config) {
            this.embeddingService = Objects.requireNonNull(embeddingService, "embeddingService 不能为空");
            this.qdrantVectorService = Objects.requireNonNull(qdrantVectorService, "qdrantVectorService 不能为空");
            this.config = Objects.requireNonNull(config, "config 不能为空");
        }

        @Override
        public List<RetrievedCodeCandidate> search(RetrievalAblationGroup.ChunkingStrategy strategy,
                                                   Long logicalRepoId,
                                                   String commitSha,
                                                   String query,
                                                   int topK,
                                                   String languageFilter) {
            long storageRepoId = RetrievalLiveEvalConfig.storageRepoIdFor(logicalRepoId, strategy);
            float[] queryVector = executeWithRateLimitBackoff(
                    "embedQuery(" + strategy.code() + ")",
                    config.queryMaxRetries(),
                    config.embedBaseBackoffMs(),
                    config,
                    () -> embeddingService.embedQuery(query)
            );
            List<QdrantSearchHit> hits = executeWithRateLimitBackoff(
                    "qdrantSearch(" + strategy.code() + ")",
                    config.queryMaxRetries(),
                    Math.min(1000L, config.embedBaseBackoffMs()),
                    config,
                    () -> qdrantVectorService.searchScoped(storageRepoId, commitSha, queryVector, topK, languageFilter)
            );
            if (hits == null || hits.isEmpty()) {
                return List.of();
            }

            List<RetrievedCodeCandidate> mapped = new ArrayList<>(hits.size());
            int rank = 1;
            for (QdrantSearchHit hit : hits) {
                // 严格校验 Qdrant 返回点位属于当前策略对应的独立 storageRepoId 与目标 commitSha
                if (hit == null
                        || !Objects.equals(storageRepoId, hit.repoId())
                        || !Objects.equals(commitSha, hit.commitSha())) {
                    continue;
                }
                Set<String> sources = new LinkedHashSet<>();
                sources.add("VECTOR");
                mapped.add(RetrievedCodeCandidate.builder()
                        .pointId(hit.pointId())
                        // 验证隔离后再映射回逻辑 repoId，保证 A 组评分及 D/E 组与 MySQL 关键词合并口径一致
                        .repoId(logicalRepoId)
                        .commitSha(hit.commitSha())
                        .filePath(hit.filePath())
                        .language(hit.language())
                        .symbolType(hit.symbolType())
                        .symbolName(hit.symbolName())
                        .qualifiedName(hit.qualifiedName())
                        .signature(hit.signature())
                        .annotations(hit.annotations())
                        .calledSymbols(hit.calledSymbols())
                        .startLine(hit.startLine())
                        .endLine(hit.endLine())
                        .content(hit.content())
                        .vectorScore(Math.round(hit.score() * 10000.0d) / 10000.0d)
                        .vectorRank(rank++)
                        .recallSources(sources)
                        .build());
            }
            return mapped;
        }
    }

    /**
     * 1C 真实精排适配器：复用生产 {@link SiliconFlowRerankService}，带限速退避与脱敏错误包装。
     */
    public static final class ResilientLiveRerankAdapter implements RetrievalAblationPorts.RerankPort {

        private final SiliconFlowRerankService rerankService;
        private final RetrievalLiveEvalConfig config;

        /**
         * 构造 1C 精排适配器。
         *
         * @param rerankService 生产硅基流动 Rerank 服务
         * @param config        1C 配置
         */
        public ResilientLiveRerankAdapter(SiliconFlowRerankService rerankService,
                                          RetrievalLiveEvalConfig config) {
            this.rerankService = Objects.requireNonNull(rerankService, "rerankService 不能为空");
            this.config = Objects.requireNonNull(config, "config 不能为空");
        }

        @Override
        public List<RetrievedCodeCandidate> rerank(String query,
                                                   List<RetrievedCodeCandidate> candidates,
                                                   int topN) {
            return executeWithRateLimitBackoff(
                    "siliconFlowRerank",
                    config.queryMaxRetries(),
                    config.embedBaseBackoffMs(),
                    config,
                    () -> rerankService.rerank(query, candidates, topN)
            );
        }
    }

    /**
     * 装配基于真实 {@link CodeSymbolMapper} 的生产 {@link KeywordSymbolRetriever} 端口。
     *
     * @param symbolRepository 符号仓储
     * @param objectMapper     Jackson 序列化器
     * @return 真实关键词检索端口
     */
    public static RetrievalAblationPorts.KeywordSearchPort createLiveKeywordPort(SymbolRepository symbolRepository,
                                                                                 ObjectMapper objectMapper) {
        KeywordSymbolRetriever retriever = new KeywordSymbolRetriever(symbolRepository.codeSymbolMapper(), objectMapper);
        return new RetrievalAblationPorts.RealKeywordSearchAdapter(retriever);
    }

    /**
     * 带限速指数退避与敏感信息脱敏的通用调用包装器。
     * <p>
     * 对 400/401/403/503 等配置或鉴权错误立即快速失败（绝不无效重试），
     * 对 HTTP 429/502/504 及瞬态网络异常按指数退避加抖动重试，所有抛出异常消息均经脱敏处理。
     */
    public static <T> T executeWithRateLimitBackoff(String operationLabel,
                                                    int maxAttempts,
                                                    long baseBackoffMs,
                                                    RetrievalLiveEvalConfig config,
                                                    Supplier<T> action) {
        int safeAttempts = Math.max(1, maxAttempts);
        RuntimeException lastError = null;

        for (int attempt = 1; attempt <= safeAttempts; attempt++) {
            try {
                return action.get();
            } catch (RuntimeException ex) {
                String cleanMsg = config.sanitizeMessage(ex.getMessage());
                if (isNonRetryableError(ex, cleanMsg)) {
                    throw sanitizedRuntimeException(ex, operationLabel + " 非可重试错误: " + cleanMsg);
                }
                lastError = sanitizedRuntimeException(ex, operationLabel + " 瞬态失败: " + cleanMsg);
                if (attempt < safeAttempts) {
                    long backoff = computeBackoffMs(baseBackoffMs, attempt);
                    System.out.printf("[1C-RETRY] op=%s attempt=%d/%d backoffMs=%d reason=%s%n",
                            operationLabel, attempt, safeAttempts, backoff, truncate(cleanMsg, 140));
                    sleepQuietly(backoff);
                }
            }
        }
        throw lastError != null ? lastError : new IllegalStateException(operationLabel + " 执行失败");
    }

    private static boolean isNonRetryableError(RuntimeException ex, String cleanMessage) {
        if (ex instanceof BusinessException bex) {
            int code = bex.getCode();
            if (code == 400 || code == 401 || code == 403 || code == 503) {
                return true;
            }
        }
        String lower = cleanMessage == null ? "" : cleanMessage.toLowerCase(Locale.ROOT);
        return lower.contains("http 401")
                || lower.contains("http 403")
                || lower.contains("unauthorized")
                || lower.contains("invalid api key")
                || lower.contains("authentication failed");
    }

    private static RuntimeException sanitizedRuntimeException(RuntimeException original, String sanitizedMsg) {
        if (original instanceof BusinessException bex) {
            return new BusinessException(bex.getCode(), sanitizedMsg);
        }
        return new IllegalStateException(sanitizedMsg);
    }

    private static long computeBackoffMs(long baseBackoffMs, int attempt) {
        long shift = Math.min(5, Math.max(0, attempt - 1));
        long exp = Math.min(30_000L, baseBackoffMs * (1L << shift));
        long jitter = ThreadLocalRandom.current().nextLong(0L, Math.max(1L, Math.min(500L, exp / 4 + 1)));
        return exp + jitter;
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待限速退避时被中断");
        }
    }

    private static String shortSha(String sha) {
        return sha == null ? "" : (sha.length() <= 8 ? sha : sha.substring(0, 8));
    }

    private static String truncate(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        return text.length() <= maxLen ? text : text.substring(0, maxLen) + "...";
    }
}

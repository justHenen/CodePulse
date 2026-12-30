package com.codepulse.service.eval.retrieval;

import com.codepulse.entity.CodeSymbol;
import com.codepulse.mapper.CodeSymbolMapper;
import com.codepulse.service.parser.ParsedCodeChunk;
import com.codepulse.service.retrieval.KeywordSymbolRetriever;
import com.codepulse.service.retrieval.QueryTokenizer;
import com.codepulse.service.retrieval.RetrievedCodeCandidate;
import com.codepulse.service.retrieval.SiliconFlowRerankService;
import com.codepulse.service.vector.EmbeddingService;
import com.codepulse.service.vector.QdrantSearchHit;
import com.codepulse.service.vector.QdrantVectorService;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 检索消融框架可插拔服务端口、真实生产适配器与离线 fixture 实现（1B）。
 * <p>
 * 同一套五组编排逻辑既可注入生产级 {@link EmbeddingService}/{@link QdrantVectorService}/
 * {@link KeywordSymbolRetriever}/{@link SiliconFlowRerankService}，也可注入离线内存索引与确定性 fixture
 * 执行端到端验证，全程强制按 {@code repoId + commitSha} 双键隔离。
 */
public final class RetrievalAblationPorts {

    private RetrievalAblationPorts() {
    }

    /**
     * 语义向量检索端口（区分通用行窗与 Java AST 两套独立索引）。
     */
    @FunctionalInterface
    public interface VectorSearchPort {
        /**
         * 在指定切片策略与仓库 Commit 隔离作用域下执行语义向量召回。
         *
         * @param strategy       切片策略（通用行窗或 Java AST）
         * @param repoId         仓库逻辑主键 ID
         * @param commitSha      目标 Commit SHA
         * @param query          检索问题
         * @param topK           召回条数上限
         * @param languageFilter 语言过滤（如 {@code java}）
         * @return 按向量分降序排列的候选切片列表
         */
        List<RetrievedCodeCandidate> search(RetrievalAblationGroup.ChunkingStrategy strategy,
                                            Long repoId,
                                            String commitSha,
                                            String query,
                                            int topK,
                                            String languageFilter);
    }

    /**
     * 精确符号与 BM25 关键词检索端口。
     */
    @FunctionalInterface
    public interface KeywordSearchPort {
        /**
         * 在指定仓库 Commit 隔离作用域下执行精确符号与 BM25 关键词召回。
         *
         * @param repoId         仓库逻辑主键 ID
         * @param commitSha      目标 Commit SHA
         * @param query          检索问题
         * @param topK           召回条数上限
         * @param languageFilter 语言过滤
         * @return 按关键词分降序排列的候选切片列表
         */
        List<RetrievedCodeCandidate> search(Long repoId,
                                            String commitSha,
                                            String query,
                                            int topK,
                                            String languageFilter);
    }

    /**
     * 精排重排端口。
     */
    @FunctionalInterface
    public interface RerankPort {
        /**
         * 对 RRF 融合候选切片执行精排。
         *
         * @param query      用户提问文本
         * @param candidates RRF 融合后的候选列表
         * @param topN       精排保留上限
         * @return 按精排分降序排列的候选列表
         */
        List<RetrievedCodeCandidate> rerank(String query,
                                            List<RetrievedCodeCandidate> candidates,
                                            int topN);
    }

    /**
     * 生产语义向量检索适配器：复用 {@link EmbeddingService} 与 {@link QdrantVectorService}。
     * <p>
     * 支持为 {@code GENERIC_LINE_80_15} 与 {@code JAVA_AST} 绑定各自隔离的 {@link QdrantVectorService}（例如独立集合或隔离作用域）。
     */
    public static final class RealVectorSearchAdapter implements VectorSearchPort {

        private final EmbeddingService embeddingService;
        private final Map<RetrievalAblationGroup.ChunkingStrategy, QdrantVectorService> qdrantByStrategy;

        /**
         * 构造真实语义向量检索适配器。
         *
         * @param embeddingService 生产向量化服务
         * @param qdrantByStrategy 按切片策略映射的 Qdrant 向量服务
         */
        public RealVectorSearchAdapter(EmbeddingService embeddingService,
                                       Map<RetrievalAblationGroup.ChunkingStrategy, QdrantVectorService> qdrantByStrategy) {
            this.embeddingService = Objects.requireNonNull(embeddingService, "embeddingService 不能为空");
            this.qdrantByStrategy = Map.copyOf(Objects.requireNonNull(qdrantByStrategy, "qdrantByStrategy 不能为空"));
        }

        @Override
        public List<RetrievedCodeCandidate> search(RetrievalAblationGroup.ChunkingStrategy strategy,
                                                   Long repoId,
                                                   String commitSha,
                                                   String query,
                                                   int topK,
                                                   String languageFilter) {
            QdrantVectorService qdrant = qdrantByStrategy.get(strategy);
            if (qdrant == null) {
                throw new IllegalStateException("未注册切片策略对应的 QdrantVectorService: " + strategy);
            }
            float[] queryVector = embeddingService.embedQuery(query);
            List<QdrantSearchHit> hits = qdrant.searchScoped(repoId, commitSha, queryVector, topK, languageFilter);
            List<RetrievedCodeCandidate> candidates = new ArrayList<>(hits.size());
            for (int i = 0; i < hits.size(); i++) {
                QdrantSearchHit hit = hits.get(i);
                Set<String> sources = new LinkedHashSet<>();
                sources.add("VECTOR");
                candidates.add(RetrievedCodeCandidate.builder()
                        .pointId(hit.pointId())
                        .repoId(hit.repoId())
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
                        .vectorRank(i + 1)
                        .recallSources(sources)
                        .build());
            }
            return candidates;
        }
    }

    /**
     * 生产关键词检索适配器：直接复用 {@link KeywordSymbolRetriever#searchScoped}。
     */
    public static final class RealKeywordSearchAdapter implements KeywordSearchPort {

        private final KeywordSymbolRetriever keywordSymbolRetriever;

        /**
         * 构造真实关键词检索适配器。
         *
         * @param keywordSymbolRetriever 生产精确符号与 BM25 关键词检索服务
         */
        public RealKeywordSearchAdapter(KeywordSymbolRetriever keywordSymbolRetriever) {
            this.keywordSymbolRetriever = Objects.requireNonNull(keywordSymbolRetriever, "keywordSymbolRetriever 不能为空");
        }

        @Override
        public List<RetrievedCodeCandidate> search(Long repoId,
                                                   String commitSha,
                                                   String query,
                                                   int topK,
                                                   String languageFilter) {
            return keywordSymbolRetriever.searchScoped(repoId, commitSha, query, topK, languageFilter);
        }
    }

    /**
     * 生产精排适配器：直接复用 {@link SiliconFlowRerankService#rerank}。
     */
    public static final class RealRerankAdapter implements RerankPort {

        private final SiliconFlowRerankService rerankService;

        /**
         * 构造真实 Rerank 精排适配器。
         *
         * @param rerankService 生产硅基流动 Rerank 精排服务
         */
        public RealRerankAdapter(SiliconFlowRerankService rerankService) {
            this.rerankService = Objects.requireNonNull(rerankService, "rerankService 不能为空");
        }

        @Override
        public List<RetrievedCodeCandidate> rerank(String query,
                                                   List<RetrievedCodeCandidate> candidates,
                                                   int topN) {
            return rerankService.rerank(query, candidates, topN);
        }
    }

    /**
     * 离线内存符号存储（对齐生产 {@link CodeSymbolMapper} 精确符号与全文召回语义），
     * 可直接装配到生产 {@link KeywordSymbolRetriever} 中执行真实的 Okapi BM25 与字段加权排序。
     */
    public static final class InMemoryKeywordSymbolStore {

        private final List<CodeSymbol> symbols = new ArrayList<>();
        private final ObjectMapper objectMapper;
        private long nextId = 1L;

        /**
         * 构造内存符号存储。
         *
         * @param objectMapper JSON 序列化器
         */
        public InMemoryKeywordSymbolStore(ObjectMapper objectMapper) {
            this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
        }

        /**
         * 将解析产出的切片列表批量写入指定 {@code repoId + commitSha} 隔离作用域。
         *
         * @param repoId    仓库主键 ID
         * @param commitSha Commit SHA
         * @param chunks    切片列表
         */
        public void indexChunks(Long repoId, String commitSha, List<ParsedCodeChunk> chunks) {
            for (int i = 0; i < chunks.size(); i++) {
                ParsedCodeChunk chunk = chunks.get(i);
                String pointId = deterministicPointId(repoId, commitSha, chunk, i);
                symbols.add(CodeSymbol.builder()
                        .id(nextId++)
                        .pointId(pointId)
                        .repoId(repoId)
                        .commitSha(commitSha)
                        .filePath(chunk.filePath())
                        .language(chunk.language())
                        .symbolType(chunk.symbolType().name())
                        .symbolName(chunk.symbolName())
                        .qualifiedName(chunk.qualifiedName())
                        .signature(chunk.signature())
                        .annotations(writeJsonList(chunk.annotations()))
                        .calledSymbols(writeJsonList(chunk.calledSymbols()))
                        .startLine(chunk.startLine())
                        .endLine(chunk.endLine())
                        .content(chunk.content())
                        .build());
            }
        }

        /**
         * 基于当前内存符号库装配生产 {@link KeywordSymbolRetriever}。
         *
         * @return 真实 {@link KeywordSymbolRetriever} 实例
         */
        public KeywordSymbolRetriever createKeywordSymbolRetriever() {
            return new KeywordSymbolRetriever(asCodeSymbolMapper(), objectMapper);
        }

        /**
         * 暴露实现 {@link CodeSymbolMapper} 检索接口的内存动态代理。
         */
        @SuppressWarnings("unchecked")
        public CodeSymbolMapper asCodeSymbolMapper() {
            return (CodeSymbolMapper) Proxy.newProxyInstance(
                    CodeSymbolMapper.class.getClassLoader(),
                    new Class<?>[]{CodeSymbolMapper.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "selectExactSymbolCandidates" -> selectExactSymbolCandidates(
                                (Long) args[0], (String) args[1], (String) args[2], (List<String>) args[3], (Integer) args[4]);
                        case "selectFulltextCandidates" -> selectFulltextCandidates(
                                (Long) args[0], (String) args[1], (String) args[2], (String) args[3], (Integer) args[4]);
                        case "countByRepoAndCommit" -> symbols.stream()
                                .filter(s -> Objects.equals(args[0], s.getRepoId()) && Objects.equals(args[1], s.getCommitSha()))
                                .count();
                        case "toString" -> "InMemoryRetrievalCodeSymbolMapper(size=" + symbols.size() + ")";
                        default -> throw new UnsupportedOperationException("离线内存 Mapper 未实现方法: " + method.getName());
                    }
            );
        }

        private List<CodeSymbol> selectExactSymbolCandidates(Long repoId,
                                                             String commitSha,
                                                             String language,
                                                             List<String> terms,
                                                             int limit) {
            if (repoId == null || commitSha == null || terms == null || terms.isEmpty() || limit <= 0) {
                return List.of();
            }
            List<String> lowerTerms = terms.stream()
                    .filter(Objects::nonNull)
                    .map(t -> t.toLowerCase(Locale.ROOT))
                    .toList();
            return symbols.stream()
                    .filter(s -> matchesScope(s, repoId, commitSha, language))
                    .filter(s -> {
                        for (String t : lowerTerms) {
                            if (containsIgnoreCase(s.getSymbolName(), t)
                                    || containsIgnoreCase(s.getQualifiedName(), t)
                                    || containsIgnoreCase(s.getAnnotations(), t)
                                    || containsIgnoreCase(s.getFilePath(), t)
                                    || containsIgnoreCase(s.getSignature(), t)
                                    || containsIgnoreCase(s.getCalledSymbols(), t)) {
                                return true;
                            }
                        }
                        return false;
                    })
                    .sorted(Comparator.comparing(CodeSymbol::getId, Comparator.nullsLast(Comparator.naturalOrder())))
                    .limit(limit)
                    .toList();
        }

        private List<CodeSymbol> selectFulltextCandidates(Long repoId,
                                                          String commitSha,
                                                          String language,
                                                          String queryText,
                                                          int limit) {
            if (repoId == null || commitSha == null || queryText == null || queryText.isBlank() || limit <= 0) {
                return List.of();
            }
            QueryTokenizer.ParsedQuery parsed = QueryTokenizer.parseQuery(queryText);
            Set<String> queryTerms = new LinkedHashSet<>(parsed.bm25Terms());
            if (queryTerms.isEmpty()) {
                return List.of();
            }
            record ScoredRow(CodeSymbol symbol, int hits) {
            }
            List<ScoredRow> matched = new ArrayList<>();
            for (CodeSymbol sym : symbols) {
                if (!matchesScope(sym, repoId, commitSha, language)) {
                    continue;
                }
                String doc = (safe(sym.getSymbolName()) + "\n" + safe(sym.getQualifiedName()) + "\n"
                        + safe(sym.getSignature()) + "\n" + safe(sym.getContent())).toLowerCase(Locale.ROOT);
                int hits = 0;
                for (String term : queryTerms) {
                    if (doc.contains(term)) {
                        hits++;
                    }
                }
                if (hits > 0) {
                    matched.add(new ScoredRow(sym, hits));
                }
            }
            matched.sort(Comparator.comparingInt(ScoredRow::hits).reversed()
                    .thenComparing(r -> r.symbol().getId(), Comparator.nullsLast(Comparator.naturalOrder())));
            return matched.stream().limit(limit).map(ScoredRow::symbol).toList();
        }

        private boolean matchesScope(CodeSymbol s, Long repoId, String commitSha, String language) {
            if (!Objects.equals(repoId, s.getRepoId()) || !Objects.equals(commitSha, s.getCommitSha())) {
                return false;
            }
            return language == null || language.isBlank()
                    || language.equalsIgnoreCase(s.getLanguage());
        }

        private boolean containsIgnoreCase(String raw, String lowerNeedle) {
            return raw != null && raw.toLowerCase(Locale.ROOT).contains(lowerNeedle);
        }

        private String safe(String raw) {
            return raw == null ? "" : raw;
        }

        private String writeJsonList(List<String> list) {
            if (list == null || list.isEmpty()) {
                return "[]";
            }
            try {
                return objectMapper.writeValueAsString(list);
            } catch (Exception ex) {
                return "[]";
            }
        }
    }

    /**
     * 离线语义向量检索 fixture（不联网、不调用外部模型，仅用于验证框架五组编排、跨版本隔离与报告生成，
     * 严禁将其结果视为真实 {@code BAAI/bge-m3} 评测成绩）。
     */
    public static final class OfflineVectorFixture implements VectorSearchPort {

        private final List<IndexedVectorChunk> store = new ArrayList<>();

        /**
         * 将指定切片策略的切片列表写入离线向量 fixture。
         *
         * @param strategy  切片策略
         * @param repoId    仓库主键 ID
         * @param commitSha Commit SHA
         * @param chunks    代码切片列表
         */
        public void indexChunks(RetrievalAblationGroup.ChunkingStrategy strategy,
                                Long repoId,
                                String commitSha,
                                List<ParsedCodeChunk> chunks) {
            for (int i = 0; i < chunks.size(); i++) {
                ParsedCodeChunk chunk = chunks.get(i);
                String pointId = deterministicPointId(repoId, commitSha, chunk, i);
                String embeddingText = chunk.buildEmbeddingText(4000);
                Map<String, Double> tfVector = toNormalizedTermVector(embeddingText);
                store.add(new IndexedVectorChunk(strategy, pointId, repoId, commitSha, chunk, tfVector));
            }
        }

        @Override
        public List<RetrievedCodeCandidate> search(RetrievalAblationGroup.ChunkingStrategy strategy,
                                                   Long repoId,
                                                   String commitSha,
                                                   String query,
                                                   int topK,
                                                   String languageFilter) {
            if (repoId == null || commitSha == null || commitSha.isBlank() || query == null || query.isBlank()) {
                return List.of();
            }
            Map<String, Double> queryVec = toNormalizedTermVector(query);
            if (queryVec.isEmpty()) {
                return List.of();
            }
            record ScoredChunk(IndexedVectorChunk entry, double score) {
            }
            List<ScoredChunk> hits = new ArrayList<>();
            for (IndexedVectorChunk entry : store) {
                if (entry.strategy() != strategy) {
                    continue;
                }
                if (!Objects.equals(repoId, entry.repoId()) || !Objects.equals(commitSha, entry.commitSha())) {
                    continue;
                }
                if (languageFilter != null && !languageFilter.isBlank()
                        && !languageFilter.equalsIgnoreCase(entry.chunk().language())) {
                    continue;
                }
                double sim = cosineSimilarity(queryVec, entry.tfVector());
                if (sim > 0.0d) {
                    hits.add(new ScoredChunk(entry, sim));
                }
            }
            hits.sort(Comparator.comparingDouble(ScoredChunk::score).reversed()
                    .thenComparing(h -> h.entry().chunk().filePath())
                    .thenComparingInt(h -> h.entry().chunk().startLine()));

            int limit = Math.min(Math.max(1, topK), hits.size());
            List<RetrievedCodeCandidate> results = new ArrayList<>(limit);
            for (int i = 0; i < limit; i++) {
                ScoredChunk hit = hits.get(i);
                ParsedCodeChunk c = hit.entry().chunk();
                Set<String> sources = new LinkedHashSet<>();
                sources.add("VECTOR");
                results.add(RetrievedCodeCandidate.builder()
                        .pointId(hit.entry().pointId())
                        .repoId(hit.entry().repoId())
                        .commitSha(hit.entry().commitSha())
                        .filePath(c.filePath())
                        .language(c.language())
                        .symbolType(c.symbolType().name())
                        .symbolName(c.symbolName())
                        .qualifiedName(c.qualifiedName())
                        .signature(c.signature())
                        .annotations(c.annotations())
                        .calledSymbols(c.calledSymbols())
                        .startLine(c.startLine())
                        .endLine(c.endLine())
                        .content(c.content())
                        .vectorScore(Math.round(hit.score() * 10000.0d) / 10000.0d)
                        .vectorRank(i + 1)
                        .recallSources(sources)
                        .build());
            }
            return results;
        }

        private record IndexedVectorChunk(
                RetrievalAblationGroup.ChunkingStrategy strategy,
                String pointId,
                Long repoId,
                String commitSha,
                ParsedCodeChunk chunk,
                Map<String, Double> tfVector
        ) {
        }
    }

    /**
     * 离线确定性精排 fixture（基于 {@link RetrievedCodeCandidate#buildRerankDocument(int)} 文本词项重合度与 RRF 融合信号重排，
     * 仅用于验证 E 组精排流程与报告格式，严禁将其结果视为真实 {@code BAAI/bge-reranker-v2-m3} 评测成绩）。
     */
    public static final class OfflineRerankFixture implements RerankPort {

        private static final int RERANK_MAX_DOC_CHARS = 2500;

        @Override
        public List<RetrievedCodeCandidate> rerank(String query,
                                                   List<RetrievedCodeCandidate> candidates,
                                                   int topN) {
            if (candidates == null || candidates.isEmpty()) {
                return List.of();
            }
            Map<String, Double> queryVec = toNormalizedTermVector(query);
            List<RetrievedCodeCandidate> ranked = new ArrayList<>(candidates.size());
            for (RetrievedCodeCandidate original : candidates) {
                String docText = original.buildRerankDocument(RERANK_MAX_DOC_CHARS);
                double lexicalSim = cosineSimilarity(queryVec, toNormalizedTermVector(docText));
                double rrfBonus = Math.min(0.25d, original.getRrfScore() * 5.0d);
                double score = Math.min(1.0d, Math.round((0.75d * lexicalSim + rrfBonus) * 10000.0d) / 10000.0d);
                RetrievedCodeCandidate copy = copyCandidate(original);
                copy.setRerankScore(score);
                ranked.add(copy);
            }
            ranked.sort(Comparator
                    .comparing(RetrievedCodeCandidate::getRerankScore, Comparator.nullsLast(Comparator.reverseOrder()))
                    .thenComparing(RetrievedCodeCandidate::getRrfScore, Comparator.reverseOrder())
                    .thenComparing(RetrievedCodeCandidate::getFilePath, Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparingInt(RetrievedCodeCandidate::getStartLine));
            int limit = Math.min(Math.max(1, topN), ranked.size());
            return new ArrayList<>(ranked.subList(0, limit));
        }
    }

    /**
     * 构造稳定确定性 Point UUID（保证同策略下同一切片在向量路与关键词路拥有完全一致的 {@code pointId} 供 RRF 融合去重）。
     */
    public static String deterministicPointId(Long repoId, String commitSha, ParsedCodeChunk chunk, int ordinal) {
        String key = repoId + "|" + commitSha + "|" + chunk.filePath() + "|"
                + chunk.startLine() + "|" + chunk.endLine() + "|" + chunk.qualifiedName() + "|" + ordinal;
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
    }

    /**
     * 深拷贝候选对象核心字段，防止不同实验组或精排阶段共享可变状态造成串扰。
     */
    public static RetrievedCodeCandidate copyCandidate(RetrievedCodeCandidate src) {
        return RetrievedCodeCandidate.builder()
                .pointId(src.getPointId())
                .repoId(src.getRepoId())
                .commitSha(src.getCommitSha())
                .filePath(src.getFilePath())
                .language(src.getLanguage())
                .symbolType(src.getSymbolType())
                .symbolName(src.getSymbolName())
                .qualifiedName(src.getQualifiedName())
                .signature(src.getSignature())
                .annotations(src.getAnnotations() == null ? List.of() : List.copyOf(src.getAnnotations()))
                .calledSymbols(src.getCalledSymbols() == null ? List.of() : List.copyOf(src.getCalledSymbols()))
                .startLine(src.getStartLine())
                .endLine(src.getEndLine())
                .content(src.getContent())
                .vectorScore(src.getVectorScore())
                .vectorRank(src.getVectorRank())
                .keywordScore(src.getKeywordScore())
                .keywordRank(src.getKeywordRank())
                .rrfScore(src.getRrfScore())
                .rerankScore(src.getRerankScore())
                .recallSources(src.getRecallSources() == null ? new LinkedHashSet<>() : new LinkedHashSet<>(src.getRecallSources()))
                .build();
    }

    private static Map<String, Double> toNormalizedTermVector(String text) {
        List<String> tokens = QueryTokenizer.tokenizeDocument(text);
        if (tokens.isEmpty()) {
            return Map.of();
        }
        Map<String, Double> tf = new HashMap<>();
        for (String token : tokens) {
            tf.merge(token, 1.0d, Double::sum);
        }
        double normSq = 0.0d;
        for (double v : tf.values()) {
            normSq += v * v;
        }
        double norm = Math.sqrt(normSq);
        if (norm <= 0.0d) {
            return Map.of();
        }
        Map<String, Double> normalized = new HashMap<>(tf.size());
        for (Map.Entry<String, Double> entry : tf.entrySet()) {
            normalized.put(entry.getKey(), entry.getValue() / norm);
        }
        return normalized;
    }

    private static double cosineSimilarity(Map<String, Double> left, Map<String, Double> right) {
        if (left.isEmpty() || right.isEmpty()) {
            return 0.0d;
        }
        Map<String, Double> smaller = left.size() <= right.size() ? left : right;
        Map<String, Double> larger = smaller == left ? right : left;
        double dot = 0.0d;
        for (Map.Entry<String, Double> entry : smaller.entrySet()) {
            Double other = larger.get(entry.getKey());
            if (other != null) {
                dot += entry.getValue() * other;
            }
        }
        return dot;
    }
}

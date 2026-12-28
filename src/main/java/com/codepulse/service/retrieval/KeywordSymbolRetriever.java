package com.codepulse.service.retrieval;

import com.codepulse.entity.CodeSymbol;
import com.codepulse.exception.BusinessException;
import com.codepulse.mapper.CodeSymbolMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 精确符号 + Okapi BM25 关键词检索引擎。
 * <p>
 * 强制按 {@code repoId + commitSha} 从 {@code cp_code_symbol} 隔离拉取精确符号命中与 MySQL
 * {@code FULLTEXT (ngram)} 全文命中，并在内存层执行标准 Okapi BM25（{@code k1=1.5, b=0.75}）与符号字段加权打分，
 * 补齐纯向量检索对精确类名、方法名、注解与错误码召回不足的短板。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KeywordSymbolRetriever {

    private static final double BM25_K1 = 1.5d;
    private static final double BM25_B = 0.75d;
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {
    };

    private final CodeSymbolMapper codeSymbolMapper;
    private final ObjectMapper objectMapper;

    /**
     * 在指定仓库与 Commit 物理隔离范围内执行精确符号与 BM25 关键词检索。
     *
     * @param repoId         仓库主键 ID（必填）
     * @param commitSha      目标 Commit SHA（必填）
     * @param query          用户自然语言或代码符号查询
     * @param limit          最终返回条数上限
     * @param languageFilter 可选语言过滤
     * @return 按 BM25 + 精确符号综合分降序排列的候选列表
     */
    public List<RetrievedCodeCandidate> searchScoped(Long repoId,
                                                     String commitSha,
                                                     String query,
                                                     int limit,
                                                     String languageFilter) {
        if (repoId == null || commitSha == null || commitSha.isBlank()) {
            throw new BusinessException(400, "关键词检索必须同时提供 repoId 与 commitSha 隔离条件");
        }
        if (query == null || query.isBlank()) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(100, limit));
        String normalizedCommit = commitSha.trim();
        String normalizedLang = (languageFilter == null || languageFilter.isBlank())
                ? null
                : languageFilter.trim().toLowerCase(Locale.ROOT);

        QueryTokenizer.ParsedQuery parsed = QueryTokenizer.parseQuery(query);
        int dbFetchLimit = Math.min(120, Math.max(safeLimit * 3, 40));

        Map<String, CodeSymbol> candidatePool = new LinkedHashMap<>();
        Map<String, Integer> fulltextRankMap = new HashMap<>();

        // 1. 精确符号 / 注解 / 文件路径 / 调用符号隔离检索
        if (!parsed.sqlLookupTerms().isEmpty()) {
            List<CodeSymbol> exactRows = codeSymbolMapper.selectExactSymbolCandidates(
                    repoId, normalizedCommit, normalizedLang, parsed.sqlLookupTerms(), dbFetchLimit);
            for (CodeSymbol row : exactRows) {
                if (isSameScope(row, repoId, normalizedCommit)) {
                    candidatePool.putIfAbsent(row.getPointId(), row);
                }
            }
        }

        // 2. MySQL FULLTEXT ngram 全文索引隔离检索
        try {
            List<CodeSymbol> fulltextRows = codeSymbolMapper.selectFulltextCandidates(
                    repoId, normalizedCommit, normalizedLang, query.trim(), dbFetchLimit);
            int ftRank = 1;
            for (CodeSymbol row : fulltextRows) {
                if (isSameScope(row, repoId, normalizedCommit)) {
                    candidatePool.putIfAbsent(row.getPointId(), row);
                    fulltextRankMap.putIfAbsent(row.getPointId(), ftRank++);
                }
            }
        } catch (Exception ex) {
            log.warn("MySQL FULLTEXT 召回异常，降级仅使用精确符号候选: repoId={}, reason={}", repoId, ex.getMessage());
        }

        if (candidatePool.isEmpty()) {
            return List.of();
        }

        // 3. 在候选池内计算 Okapi BM25 + 精确符号/注解/路径加权得分
        return rankWithBm25(new ArrayList<>(candidatePool.values()), parsed, fulltextRankMap, safeLimit);
    }

    /**
     * 对已隔离的符号候选列表执行 Okapi BM25 与代码符号字段加权排序（包级可见便于独立单测）。
     *
     * @param symbols         候选符号实体列表
     * @param parsed          结构化查询分词
     * @param fulltextRankMap MySQL 全文召回位次映射（可为空）
     * @param limit           输出上限
     * @return 排序并附带 {@code keywordScore} 与 {@code keywordRank} 的候选列表
     */
    List<RetrievedCodeCandidate> rankWithBm25(List<CodeSymbol> symbols,
                                              QueryTokenizer.ParsedQuery parsed,
                                              Map<String, Integer> fulltextRankMap,
                                              int limit) {
        if (symbols == null || symbols.isEmpty()) {
            return List.of();
        }
        int docCount = symbols.size();
        List<Map<String, Integer>> docTermFreqs = new ArrayList<>(docCount);
        int[] docLengths = new int[docCount];
        Map<String, Integer> docFreq = new HashMap<>();
        long totalDocLength = 0L;

        for (int i = 0; i < docCount; i++) {
            CodeSymbol sym = symbols.get(i);
            String combinedText = buildSearchableText(sym);
            List<String> tokens = QueryTokenizer.tokenizeDocument(combinedText);
            docLengths[i] = Math.max(1, tokens.size());
            totalDocLength += docLengths[i];

            Map<String, Integer> tf = new HashMap<>();
            for (String token : tokens) {
                tf.merge(token, 1, Integer::sum);
            }
            docTermFreqs.add(tf);
            for (String uniqueTerm : tf.keySet()) {
                docFreq.merge(uniqueTerm, 1, Integer::sum);
            }
        }

        double avgDocLen = Math.max(1.0d, (double) totalDocLength / docCount);
        List<RetrievedCodeCandidate> scored = new ArrayList<>(docCount);

        for (int i = 0; i < docCount; i++) {
            CodeSymbol sym = symbols.get(i);
            Map<String, Integer> tfMap = docTermFreqs.get(i);
            double bm25 = 0.0d;
            for (String term : parsed.bm25Terms()) {
                int tf = tfMap.getOrDefault(term, 0);
                if (tf <= 0) {
                    continue;
                }
                int df = docFreq.getOrDefault(term, 0);
                double idf = Math.log(1.0d + (docCount - df + 0.5d) / (df + 0.5d));
                double denom = tf + BM25_K1 * (1.0d - BM25_B + BM25_B * (docLengths[i] / avgDocLen));
                bm25 += idf * ((tf * (BM25_K1 + 1.0d)) / denom);
            }

            List<String> annotations = parseJsonStringList(sym.getAnnotations());
            List<String> calledSymbols = parseJsonStringList(sym.getCalledSymbols());
            double fieldBoost = computeExactFieldBoost(sym, annotations, calledSymbols, parsed);

            Integer ftRank = fulltextRankMap == null ? null : fulltextRankMap.get(sym.getPointId());
            double fulltextBonus = ftRank == null ? 0.0d : (2.0d / (10.0d + ftRank));

            double totalScore = bm25 + fieldBoost + fulltextBonus;
            if (totalScore <= 0.0d) {
                continue;
            }

            Set<String> sources = new LinkedHashSet<>();
            sources.add("KEYWORD");
            scored.add(RetrievedCodeCandidate.builder()
                    .pointId(sym.getPointId())
                    .repoId(sym.getRepoId())
                    .commitSha(sym.getCommitSha())
                    .filePath(sym.getFilePath())
                    .language(sym.getLanguage())
                    .symbolType(sym.getSymbolType())
                    .symbolName(sym.getSymbolName())
                    .qualifiedName(sym.getQualifiedName())
                    .signature(sym.getSignature())
                    .annotations(annotations)
                    .calledSymbols(calledSymbols)
                    .startLine(sym.getStartLine())
                    .endLine(sym.getEndLine())
                    .content(sym.getContent())
                    .keywordScore(roundScore(totalScore))
                    .recallSources(sources)
                    .build());
        }

        scored.sort(Comparator.comparing(RetrievedCodeCandidate::getKeywordScore, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(RetrievedCodeCandidate::getFilePath, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparingInt(RetrievedCodeCandidate::getStartLine));

        List<RetrievedCodeCandidate> topList = scored.size() > limit ? scored.subList(0, limit) : scored;
        for (int i = 0; i < topList.size(); i++) {
            topList.get(i).setKeywordRank(i + 1);
        }
        return new ArrayList<>(topList);
    }

    private double computeExactFieldBoost(CodeSymbol sym,
                                          List<String> annotations,
                                          List<String> calledSymbols,
                                          QueryTokenizer.ParsedQuery parsed) {
        double boost = 0.0d;
        String symName = safeLower(sym.getSymbolName());
        String qualified = safeLower(sym.getQualifiedName());
        String filePath = safeLower(sym.getFilePath());
        String fileName = extractFileName(filePath);
        String signature = safeLower(sym.getSignature());

        for (String queryAnn : parsed.annotations()) {
            String lowerAnn = queryAnn.toLowerCase(Locale.ROOT);
            for (String candidateAnn : annotations) {
                if (candidateAnn.toLowerCase(Locale.ROOT).startsWith(lowerAnn)) {
                    boost += 4.5d;
                    break;
                }
            }
        }

        for (String ident : parsed.exactSymbols()) {
            String lowerIdent = ident.toLowerCase(Locale.ROOT);
            if (lowerIdent.length() < 2) {
                continue;
            }
            if (symName.equals(lowerIdent)) {
                boost += 6.0d;
            } else if (!symName.isEmpty() && symName.contains(lowerIdent)) {
                boost += 2.5d;
            }

            if (qualified.equals(lowerIdent) || fileName.equals(lowerIdent)) {
                boost += 4.5d;
            } else if (qualified.contains(lowerIdent) || filePath.contains(lowerIdent)) {
                boost += 1.8d;
            }

            if (signature.contains(lowerIdent)) {
                boost += 1.2d;
            }

            for (String call : calledSymbols) {
                if (call.toLowerCase(Locale.ROOT).contains(lowerIdent)) {
                    boost += 1.0d;
                    break;
                }
            }
        }
        return boost;
    }

    private String buildSearchableText(CodeSymbol sym) {
        StringBuilder sb = new StringBuilder();
        appendIfPresent(sb, sym.getFilePath());
        appendIfPresent(sb, sym.getSymbolName());
        appendIfPresent(sb, sym.getQualifiedName());
        appendIfPresent(sb, sym.getSignature());
        appendIfPresent(sb, sym.getAnnotations());
        appendIfPresent(sb, sym.getCalledSymbols());
        appendIfPresent(sb, sym.getContent());
        return sb.toString();
    }

    private void appendIfPresent(StringBuilder sb, String value) {
        if (value != null && !value.isBlank()) {
            sb.append(value).append('\n');
        }
    }

    private boolean isSameScope(CodeSymbol row, Long repoId, String commitSha) {
        return row != null
                && row.getPointId() != null
                && !row.getPointId().isBlank()
                && repoId.equals(row.getRepoId())
                && commitSha.equals(row.getCommitSha());
    }

    private List<String> parseJsonStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, STRING_LIST_TYPE);
        } catch (Exception ex) {
            return List.of();
        }
    }

    private String extractFileName(String path) {
        int idx = path.lastIndexOf('/');
        return idx >= 0 ? path.substring(idx + 1) : path;
    }

    private String safeLower(String raw) {
        return raw == null ? "" : raw.toLowerCase(Locale.ROOT);
    }

    private double roundScore(double raw) {
        return Math.round(raw * 10000.0d) / 10000.0d;
    }
}

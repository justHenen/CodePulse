package com.codepulse.service.retrieval;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * RRF（Reciprocal Rank Fusion）双路召回倒数排名融合工具类。
 * <p>
 * 计算公式：{@code score(d) = sum(1.0 / (k + rank_i(d)))}，天然屏蔽向量余弦相似度与 BM25 得分量纲不一致问题，
 * 让语义与符号关键词双路共同命中的代码片段获得显著排名提升。
 */
public final class RrfFusion {

    private RrfFusion() {
    }

    /**
     * 对语义向量召回列表与精确符号/BM25 关键词召回列表执行 RRF 融合并按融合分降序截取上限。
     *
     * @param vectorCandidates  Qdrant 语义向量召回列表（已按相似度降序）
     * @param keywordCandidates 精确符号与 BM25 关键词召回列表（已按关键词分降序）
     * @param rrfK              RRF 平滑常数 k（默认 60）
     * @param limit             融合后保留候选数上限
     * @return 融合排序后的去重候选列表
     */
    public static List<RetrievedCodeCandidate> fuse(List<RetrievedCodeCandidate> vectorCandidates,
                                                    List<RetrievedCodeCandidate> keywordCandidates,
                                                    int rrfK,
                                                    int limit) {
        int safeK = Math.max(1, rrfK);
        int safeLimit = Math.max(1, limit);
        Map<String, RetrievedCodeCandidate> merged = new LinkedHashMap<>();

        if (vectorCandidates != null) {
            for (int i = 0; i < vectorCandidates.size(); i++) {
                RetrievedCodeCandidate src = vectorCandidates.get(i);
                if (src == null || src.getPointId() == null || src.getPointId().isBlank()) {
                    continue;
                }
                int rank = src.getVectorRank() != null ? src.getVectorRank() : (i + 1);
                double contribution = 1.0d / (safeK + rank);

                RetrievedCodeCandidate target = merged.computeIfAbsent(src.getPointId(), id -> copyBase(src));
                target.setVectorScore(src.getVectorScore());
                target.setVectorRank(rank);
                target.setRrfScore(target.getRrfScore() + contribution);
                target.getRecallSources().add("VECTOR");
            }
        }

        if (keywordCandidates != null) {
            for (int i = 0; i < keywordCandidates.size(); i++) {
                RetrievedCodeCandidate src = keywordCandidates.get(i);
                if (src == null || src.getPointId() == null || src.getPointId().isBlank()) {
                    continue;
                }
                int rank = src.getKeywordRank() != null ? src.getKeywordRank() : (i + 1);
                double contribution = 1.0d / (safeK + rank);

                RetrievedCodeCandidate target = merged.computeIfAbsent(src.getPointId(), id -> copyBase(src));
                target.setKeywordScore(src.getKeywordScore());
                target.setKeywordRank(rank);
                target.setRrfScore(target.getRrfScore() + contribution);
                target.getRecallSources().add("KEYWORD");
                // 若向量端 payload 内容被截断，优先保留数据库完整源码切片
                if (src.getContent() != null && (target.getContent() == null || src.getContent().length() > target.getContent().length())) {
                    target.setContent(src.getContent());
                }
            }
        }

        List<RetrievedCodeCandidate> result = new ArrayList<>(merged.values());
        for (RetrievedCodeCandidate item : result) {
            item.setRrfScore(Math.round(item.getRrfScore() * 1_000_000.0d) / 1_000_000.0d);
        }
        result.sort(Comparator.comparingDouble(RetrievedCodeCandidate::getRrfScore).reversed()
                .thenComparing(RetrievedCodeCandidate::getVectorScore, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(RetrievedCodeCandidate::getKeywordScore, Comparator.nullsLast(Comparator.reverseOrder())));

        return result.size() > safeLimit ? new ArrayList<>(result.subList(0, safeLimit)) : result;
    }

    private static RetrievedCodeCandidate copyBase(RetrievedCodeCandidate src) {
        Set<String> sources = new LinkedHashSet<>();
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
                .rrfScore(0.0d)
                .recallSources(sources)
                .build();
    }
}

package com.codepulse.service.eval.retrieval;

import com.codepulse.service.retrieval.RetrievedCodeCandidate;
import com.codepulse.service.retrieval.RrfFusion;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * RAG 检索消融五组（A-E）编排执行器（1B）。
 * <p>
 * 支持按仓库、题目 ID 与实验组独立筛选执行，固定统一超参（20/20/k60/15/5），
 * 复用生产 {@link RrfFusion} 算法，并在每题每组完整保留各阶段候选、分阶段耗时、失败与降级标记
 * 及跨版本/跨仓库防御性隔离拦截计数。
 */
public class RetrievalAblationRunner {

    private final RetrievalAblationPorts.VectorSearchPort vectorSearchPort;
    private final RetrievalAblationPorts.KeywordSearchPort keywordSearchPort;
    private final RetrievalAblationPorts.RerankPort rerankPort;
    private final AblationHyperParams hyperParams;

    /**
     * 构造五组检索消融执行器（构造器注入）。
     *
     * @param vectorSearchPort  语义向量召回端口（真实适配器或离线 fixture）
     * @param keywordSearchPort 关键词/精确符号召回端口（真实适配器或内存代理包装的生产检索器）
     * @param rerankPort        Rerank 精排端口（真实适配器或离线 fixture）
     * @param hyperParams       固定检索超参（默认 20/20/k60/15/5）
     */
    public RetrievalAblationRunner(RetrievalAblationPorts.VectorSearchPort vectorSearchPort,
                                   RetrievalAblationPorts.KeywordSearchPort keywordSearchPort,
                                   RetrievalAblationPorts.RerankPort rerankPort,
                                   AblationHyperParams hyperParams) {
        this.vectorSearchPort = Objects.requireNonNull(vectorSearchPort, "vectorSearchPort 不能为空");
        this.keywordSearchPort = Objects.requireNonNull(keywordSearchPort, "keywordSearchPort 不能为空");
        this.rerankPort = Objects.requireNonNull(rerankPort, "rerankPort 不能为空");
        this.hyperParams = Objects.requireNonNull(hyperParams, "hyperParams 不能为空");
    }

    /**
     * 按独立筛选条件（仓库、题目、实验组）执行消融实验。
     *
     * @param dataset   正式评测数据集
     * @param selection 仓库/题目/实验组独立选择条件
     * @return 按实验组组织的完整运行结果
     */
    public AblationExecutionResult run(RetrievalEvalDataset.DatasetDocument dataset, RunSelection selection) {
        Objects.requireNonNull(dataset, "dataset 不能为空");
        RunSelection effectiveSelection = selection == null ? RunSelection.all() : selection;
        Map<String, RetrievalEvalDataset.RepoTarget> repoMap = RetrievalEvalDataset.indexRepositories(dataset);

        List<RetrievalEvalDataset.EvalQuestion> selectedQuestions = dataset.questions().stream()
                .filter(q -> effectiveSelection.repoKeys().isEmpty() || effectiveSelection.repoKeys().contains(q.repoKey()))
                .filter(q -> effectiveSelection.questionIds().isEmpty() || effectiveSelection.questionIds().contains(q.id()))
                .toList();

        List<RetrievalAblationGroup> selectedGroups = effectiveSelection.groups().isEmpty()
                ? List.of(RetrievalAblationGroup.values())
                : effectiveSelection.groups();

        Map<RetrievalAblationGroup, List<QueryGroupRun>> runsByGroup = new LinkedHashMap<>();
        for (RetrievalAblationGroup group : selectedGroups) {
            List<QueryGroupRun> groupRuns = new ArrayList<>(selectedQuestions.size());
            for (RetrievalEvalDataset.EvalQuestion question : selectedQuestions) {
                RetrievalEvalDataset.RepoTarget repo = repoMap.get(question.repoKey());
                if (repo == null) {
                    throw new IllegalStateException("题目引用了未注册仓库: " + question.repoKey());
                }
                groupRuns.add(executeSingle(group, repo, question));
            }
            runsByGroup.put(group, List.copyOf(groupRuns));
        }
        return new AblationExecutionResult(hyperParams, selectedQuestions, selectedGroups, runsByGroup);
    }

    /**
     * 执行单道题在单个实验组上的完整检索流水线，保留各阶段候选、分阶段耗时及失败/降级状态。
     *
     * @param group    消融实验组（A-E）
     * @param repo     目标仓库元数据
     * @param question 目标评测问题
     * @return 单题单组运行轨迹
     */
    public QueryGroupRun executeSingle(RetrievalAblationGroup group,
                                       RetrievalEvalDataset.RepoTarget repo,
                                       RetrievalEvalDataset.EvalQuestion question) {
        long totalStart = System.nanoTime();
        Long repoId = repo.repoId();
        String commitSha = question.commitSha();
        String query = question.question();

        List<RetrievedCodeCandidate> vectorCandidates = List.of();
        List<RetrievedCodeCandidate> keywordCandidates = List.of();
        List<RetrievedCodeCandidate> rrfCandidates = List.of();
        List<RetrievedCodeCandidate> rerankCandidates = List.of();
        List<RetrievedCodeCandidate> finalCandidates = List.of();

        long vectorMs = 0L;
        long keywordMs = 0L;
        long rrfMs = 0L;
        long rerankMs = 0L;

        boolean vectorFailed = false;
        boolean keywordFailed = false;
        boolean rerankDegraded = false;
        boolean failed = false;
        boolean degraded = false;
        List<String> errorNotes = new ArrayList<>();
        int crossScopeFiltered = 0;

        // 1. 语义向量召回阶段（A/B/D/E）
        if (group.usesVector()) {
            long start = System.nanoTime();
            try {
                List<RetrievedCodeCandidate> raw = vectorSearchPort.search(
                        group.chunkingStrategy(), repoId, commitSha, query, hyperParams.vectorTopK(), hyperParams.languageFilter());
                ScopedFilterResult filtered = filterSameScope(raw, repoId, commitSha);
                vectorCandidates = filtered.kept();
                crossScopeFiltered += filtered.rejectedCount();
            } catch (RuntimeException ex) {
                vectorFailed = true;
                errorNotes.add("VECTOR_ERROR: " + safeMessage(ex));
            }
            vectorMs = elapsedMs(start);
        }

        // 2. 精确符号 + BM25 关键词召回阶段（C/D/E）
        if (group.usesKeyword()) {
            long start = System.nanoTime();
            try {
                List<RetrievedCodeCandidate> raw = keywordSearchPort.search(
                        repoId, commitSha, query, hyperParams.keywordTopK(), hyperParams.languageFilter());
                ScopedFilterResult filtered = filterSameScope(raw, repoId, commitSha);
                keywordCandidates = filtered.kept();
                crossScopeFiltered += filtered.rejectedCount();
            } catch (RuntimeException ex) {
                keywordFailed = true;
                errorNotes.add("KEYWORD_ERROR: " + safeMessage(ex));
            }
            keywordMs = elapsedMs(start);
        }

        // 3. 按组执行融合与精排编排
        switch (group) {
            case A_GENERIC_VECTOR, B_AST_VECTOR -> {
                if (vectorFailed) {
                    failed = true;
                    finalCandidates = List.of();
                } else {
                    finalCandidates = sliceTop(vectorCandidates, hyperParams.finalTopK());
                }
            }
            case C_AST_KEYWORD -> {
                if (keywordFailed) {
                    failed = true;
                    finalCandidates = List.of();
                } else {
                    finalCandidates = sliceTop(keywordCandidates, hyperParams.finalTopK());
                }
            }
            case D_AST_RRF -> {
                if (vectorFailed && keywordFailed) {
                    failed = true;
                    finalCandidates = List.of();
                } else {
                    if (vectorFailed || keywordFailed) {
                        degraded = true;
                    }
                    long rrfStart = System.nanoTime();
                    rrfCandidates = RrfFusion.fuse(
                            vectorCandidates, keywordCandidates, hyperParams.rrfK(), hyperParams.rerankCandidateLimit());
                    rrfMs = elapsedMs(rrfStart);
                    finalCandidates = sliceTop(rrfCandidates, hyperParams.finalTopK());
                }
            }
            case E_AST_RRF_RERANK -> {
                if (vectorFailed && keywordFailed) {
                    failed = true;
                    finalCandidates = List.of();
                } else {
                    if (vectorFailed || keywordFailed) {
                        degraded = true;
                    }
                    long rrfStart = System.nanoTime();
                    rrfCandidates = RrfFusion.fuse(
                            vectorCandidates, keywordCandidates, hyperParams.rrfK(), hyperParams.rerankCandidateLimit());
                    rrfMs = elapsedMs(rrfStart);
                    if (rrfCandidates.isEmpty()) {
                        finalCandidates = List.of();
                    } else {
                        long rerankStart = System.nanoTime();
                        try {
                            List<RetrievedCodeCandidate> rawReranked = rerankPort.rerank(
                                    query, rrfCandidates, hyperParams.finalTopK());
                            ScopedFilterResult filtered = filterSameScope(rawReranked, repoId, commitSha);
                            rerankCandidates = filtered.kept();
                            crossScopeFiltered += filtered.rejectedCount();
                            finalCandidates = sliceTop(rerankCandidates, hyperParams.finalTopK());
                        } catch (RuntimeException ex) {
                            // 对齐 HybridRetrievalService：Rerank 瞬态异常平滑降级为 RRF Top-5，保留降级标记
                            rerankDegraded = true;
                            degraded = true;
                            errorNotes.add("RERANK_DEGRADED: " + safeMessage(ex));
                            finalCandidates = sliceTop(rrfCandidates, hyperParams.finalTopK());
                        }
                        rerankMs = elapsedMs(rerankStart);
                    }
                }
            }
        }

        long totalMs = elapsedMs(totalStart);
        String failureReason = errorNotes.isEmpty() ? "" : String.join(" | ", errorNotes);
        return new QueryGroupRun(
                group,
                question.id(),
                question.repoKey(),
                repoId,
                commitSha,
                question.category(),
                question.question(),
                vectorCandidates,
                keywordCandidates,
                rrfCandidates,
                rerankCandidates,
                finalCandidates,
                new StageTimingsMs(vectorMs, keywordMs, rrfMs, rerankMs, totalMs),
                failed,
                degraded,
                vectorFailed,
                keywordFailed,
                rerankDegraded,
                failureReason,
                crossScopeFiltered
        );
    }

    private ScopedFilterResult filterSameScope(List<RetrievedCodeCandidate> raw, Long expectedRepoId, String expectedCommitSha) {
        if (raw == null || raw.isEmpty()) {
            return new ScopedFilterResult(List.of(), 0);
        }
        List<RetrievedCodeCandidate> kept = new ArrayList<>(raw.size());
        int rejected = 0;
        for (RetrievedCodeCandidate c : raw) {
            if (c == null
                    || !Objects.equals(expectedRepoId, c.getRepoId())
                    || !Objects.equals(expectedCommitSha, c.getCommitSha())) {
                rejected++;
                continue;
            }
            kept.add(RetrievalAblationPorts.copyCandidate(c));
        }
        return new ScopedFilterResult(List.copyOf(kept), rejected);
    }

    private List<RetrievedCodeCandidate> sliceTop(List<RetrievedCodeCandidate> list, int limit) {
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        int end = Math.min(Math.max(1, limit), list.size());
        return List.copyOf(list.subList(0, end));
    }

    private long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private String safeMessage(Throwable ex) {
        return ex.getMessage() == null || ex.getMessage().isBlank()
                ? ex.getClass().getSimpleName()
                : ex.getMessage();
    }

    private record ScopedFilterResult(List<RetrievedCodeCandidate> kept, int rejectedCount) {
    }

    /**
     * 固定消融检索超参配置（默认 20/20/k60/15/5）。
     *
     * @param vectorTopK           语义向量单路召回上限
     * @param keywordTopK          关键词单路召回上限
     * @param rrfK                 RRF 平滑常数 k
     * @param rerankCandidateLimit RRF 融合送入 Rerank 的候选上限
     * @param finalTopK            最终评估与输出 Top-K
     * @param languageFilter       可选语言过滤（默认 {@code java}）
     */
    public record AblationHyperParams(
            int vectorTopK,
            int keywordTopK,
            int rrfK,
            int rerankCandidateLimit,
            int finalTopK,
            String languageFilter
    ) {
        /**
         * 返回 1B 固定标准超参（20/20/k60/15/5）。
         */
        public static AblationHyperParams standard() {
            return new AblationHyperParams(20, 20, 60, 15, 5, "java");
        }
    }

    /**
     * 独立筛选条件：可按仓库、题目 ID 与实验组任意组合裁剪运行子集。
     *
     * @param repoKeys    目标仓库集合（为空表示全部仓库）
     * @param questionIds 目标题目 ID 集合（为空表示全部题目）
     * @param groups      目标实验组列表（为空表示全部五组 A-E）
     */
    public record RunSelection(
            Set<String> repoKeys,
            Set<String> questionIds,
            List<RetrievalAblationGroup> groups
    ) {
        /**
         * 构造全量筛选条件（全部 3 仓、60 题、5 组）。
         */
        public static RunSelection all() {
            return new RunSelection(Set.of(), Set.of(), List.of(RetrievalAblationGroup.values()));
        }
    }

    /**
     * 单题单组各阶段耗时快照（毫秒）。
     */
    public record StageTimingsMs(
            long vectorMs,
            long keywordMs,
            long rrfMs,
            long rerankMs,
            long totalMs
    ) {
    }

    /**
     * 单道题在单个实验组上的完整执行轨迹（保留各阶段候选、计时、失败/降级标记与隔离拦截数）。
     */
    public record QueryGroupRun(
            RetrievalAblationGroup group,
            String questionId,
            String repoKey,
            Long repoId,
            String commitSha,
            RetrievalEvalDataset.QuestionCategory category,
            String questionText,
            List<RetrievedCodeCandidate> vectorCandidates,
            List<RetrievedCodeCandidate> keywordCandidates,
            List<RetrievedCodeCandidate> rrfCandidates,
            List<RetrievedCodeCandidate> rerankCandidates,
            List<RetrievedCodeCandidate> finalCandidates,
            StageTimingsMs timingsMs,
            boolean failed,
            boolean degraded,
            boolean vectorFailed,
            boolean keywordFailed,
            boolean rerankDegraded,
            String failureReason,
            int crossScopeFilteredCount
    ) {
    }

    /**
     * 一次消融实验执行的完整原始结果载体。
     */
    public record AblationExecutionResult(
            AblationHyperParams hyperParams,
            List<RetrievalEvalDataset.EvalQuestion> selectedQuestions,
            List<RetrievalAblationGroup> selectedGroups,
            Map<RetrievalAblationGroup, List<QueryGroupRun>> runsByGroup
    ) {
    }
}

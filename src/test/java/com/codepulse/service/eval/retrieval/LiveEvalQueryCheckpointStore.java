package com.codepulse.service.eval.retrieval;

import com.codepulse.service.retrieval.RetrievedCodeCandidate;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 1C 单题单组查询断点续跑检查点存储（存放于 {@code target/eval-retrieval/live/checkpoints/}）。
 * <p>
 * 每完成一道题的某个实验组执行后立即原子落盘（不含敏感密钥）；重跑续跑时自动复用模型、超参、Commit SHA
 * 完全一致且未发生致命失败的检查点，先前失败的题目会自动重跑以支持可恢复执行。
 */
public final class LiveEvalQueryCheckpointStore {

    private static final int SCHEMA_VERSION = 1;

    private final Path checkpointRootDir;
    private final ObjectMapper objectMapper;

    /**
     * 构造查询检查点管理器。
     *
     * @param checkpointRootDir 检查点根目录
     * @param objectMapper      Jackson 序列化器
     */
    public LiveEvalQueryCheckpointStore(Path checkpointRootDir, ObjectMapper objectMapper) {
        this.checkpointRootDir = Objects.requireNonNull(checkpointRootDir, "checkpointRootDir 不能为空");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
    }

    /**
     * 尝试加载指定 {@code (group, questionId)} 的有效非失败检查点。
     *
     * @param group          实验组
     * @param question       评测题目
     * @param expectedRepoId 期望逻辑仓库 ID
     * @param embeddingModel 期望 Embedding 模型名
     * @param rerankModel    期望 Rerank 模型名
     * @param hyperParams    期望固定超参
     * @return 若存在且元数据完全一致且未致命失败，则返回还原后的执行轨迹；否则返回 {@link Optional#empty()}
     */
    public Optional<RetrievalAblationRunner.QueryGroupRun> loadResumable(
            RetrievalAblationGroup group,
            RetrievalEvalDataset.EvalQuestion question,
            long expectedRepoId,
            String embeddingModel,
            String rerankModel,
            RetrievalAblationRunner.AblationHyperParams hyperParams) {
        Path file = resolveCheckpointFile(group, question.id());
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            CheckpointRecord rec = objectMapper.readValue(Files.readString(file, StandardCharsets.UTF_8), CheckpointRecord.class);
            if (rec == null || rec.schemaVersion() != SCHEMA_VERSION || rec.failed()) {
                return Optional.empty();
            }
            if (rec.group() != group
                    || !Objects.equals(question.id(), rec.questionId())
                    || !Objects.equals(question.commitSha(), rec.commitSha())
                    || !Objects.equals(expectedRepoId, rec.repoId())
                    || !Objects.equals(embeddingModel, rec.embeddingModel())
                    || !Objects.equals(rerankModel, rec.rerankModel())
                    || !Objects.equals(hyperParams, rec.hyperParams())) {
                return Optional.empty();
            }
            return Optional.of(toQueryGroupRun(rec, question));
        } catch (IOException ex) {
            return Optional.empty();
        }
    }

    /**
     * 原子写入单题单组检查点（仅保存轻量定位/分数字段与脱敏备注，不保存大段源码正文或任何密钥）。
     */
    public void save(RetrievalAblationRunner.QueryGroupRun run,
                     String embeddingModel,
                     String rerankModel,
                     RetrievalAblationRunner.AblationHyperParams hyperParams,
                     String sanitizedFailureReason) throws IOException {
        Path target = resolveCheckpointFile(run.group(), run.questionId());
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");

        CheckpointRecord record = new CheckpointRecord(
                SCHEMA_VERSION,
                embeddingModel,
                rerankModel,
                hyperParams,
                run.group(),
                run.questionId(),
                run.repoKey(),
                run.repoId(),
                run.commitSha(),
                run.category(),
                toLiteList(run.vectorCandidates()),
                toLiteList(run.keywordCandidates()),
                toLiteList(run.rrfCandidates()),
                toLiteList(run.rerankCandidates()),
                toLiteList(run.finalCandidates()),
                run.timingsMs(),
                run.failed(),
                run.degraded(),
                run.vectorFailed(),
                run.keywordFailed(),
                run.rerankDegraded(),
                sanitizedFailureReason == null ? "" : sanitizedFailureReason,
                run.crossScopeFilteredCount()
        );
        Files.writeString(tmp, objectMapper.writeValueAsString(record), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    Path resolveCheckpointFile(RetrievalAblationGroup group, String questionId) {
        return checkpointRootDir.resolve(group.shortCode()).resolve(questionId + ".json");
    }

    private static List<CandidateLite> toLiteList(List<RetrievedCodeCandidate> list) {
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        return list.stream().map(c -> new CandidateLite(
                c.getPointId(),
                c.getRepoId(),
                c.getCommitSha(),
                c.getFilePath(),
                c.getLanguage(),
                c.getSymbolType(),
                c.getSymbolName(),
                c.getQualifiedName(),
                c.getStartLine(),
                c.getEndLine(),
                c.getVectorScore(),
                c.getVectorRank(),
                c.getKeywordScore(),
                c.getKeywordRank(),
                c.getRrfScore(),
                c.getRerankScore(),
                c.getRecallSources() == null ? List.of() : List.copyOf(c.getRecallSources())
        )).toList();
    }

    private static List<RetrievedCodeCandidate> fromLiteList(List<CandidateLite> list) {
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        return list.stream().map(l -> RetrievedCodeCandidate.builder()
                .pointId(l.pointId())
                .repoId(l.repoId())
                .commitSha(l.commitSha())
                .filePath(l.filePath())
                .language(l.language())
                .symbolType(l.symbolType())
                .symbolName(l.symbolName())
                .qualifiedName(l.qualifiedName())
                .startLine(l.startLine())
                .endLine(l.endLine())
                .vectorScore(l.vectorScore())
                .vectorRank(l.vectorRank())
                .keywordScore(l.keywordScore())
                .keywordRank(l.keywordRank())
                .rrfScore(l.rrfScore())
                .rerankScore(l.rerankScore())
                .recallSources(l.recallSources() == null ? new LinkedHashSet<>() : new LinkedHashSet<>(l.recallSources()))
                .build()).toList();
    }

    private static RetrievalAblationRunner.QueryGroupRun toQueryGroupRun(CheckpointRecord rec,
                                                                         RetrievalEvalDataset.EvalQuestion question) {
        return new RetrievalAblationRunner.QueryGroupRun(
                rec.group(),
                rec.questionId(),
                rec.repoKey(),
                rec.repoId(),
                rec.commitSha(),
                rec.category(),
                question.question(),
                fromLiteList(rec.vectorCandidates()),
                fromLiteList(rec.keywordCandidates()),
                fromLiteList(rec.rrfCandidates()),
                fromLiteList(rec.rerankCandidates()),
                fromLiteList(rec.finalCandidates()),
                rec.timingsMs(),
                rec.failed(),
                rec.degraded(),
                rec.vectorFailed(),
                rec.keywordFailed(),
                rec.rerankDegraded(),
                rec.failureReason(),
                rec.crossScopeFilteredCount()
        );
    }

    private record CandidateLite(
            String pointId,
            Long repoId,
            String commitSha,
            String filePath,
            String language,
            String symbolType,
            String symbolName,
            String qualifiedName,
            int startLine,
            int endLine,
            Double vectorScore,
            Integer vectorRank,
            Double keywordScore,
            Integer keywordRank,
            double rrfScore,
            Double rerankScore,
            List<String> recallSources
    ) {
    }

    private record CheckpointRecord(
            int schemaVersion,
            String embeddingModel,
            String rerankModel,
            RetrievalAblationRunner.AblationHyperParams hyperParams,
            RetrievalAblationGroup group,
            String questionId,
            String repoKey,
            Long repoId,
            String commitSha,
            RetrievalEvalDataset.QuestionCategory category,
            List<CandidateLite> vectorCandidates,
            List<CandidateLite> keywordCandidates,
            List<CandidateLite> rrfCandidates,
            List<CandidateLite> rerankCandidates,
            List<CandidateLite> finalCandidates,
            RetrievalAblationRunner.StageTimingsMs timingsMs,
            boolean failed,
            boolean degraded,
            boolean vectorFailed,
            boolean keywordFailed,
            boolean rerankDegraded,
            String failureReason,
            int crossScopeFilteredCount
    ) {
    }
}

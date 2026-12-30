package com.codepulse.service.eval.retrieval;

import com.codepulse.service.parser.JavaAstCodeParser;
import com.codepulse.service.parser.ParsedCodeChunk;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Path;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 1A 正式 60 题 RAG 检索评测集离线完整性校验与显式真实 Git 历史树校验测试。
 * <p>
 * 默认测试不依赖本地 {@code work/eval/} 目录，校验总数、仓内分布、分类分布、ID/问题去重、
 * 固定 SHA、路径规范、核心行为区间紧凑上限（单条证据不超过 30 行）以及跨文件题必需证据要求；
 * 显式传入 {@code -Dcodepulse.retrieval.eval.verifyTree=true} 时通过 JGit 与生产 {@link JavaAstCodeParser}
 * 逐条核对真实历史树中的文件路径、行号边界、所属符号声明以及源码特征片段一致性。
 */
class RetrievalEvalDatasetTest {

    /**
     * 单条标准证据允许的最大行数上限（统一收紧为核心行为行区间，避免整段超长方法导致边缘行误判）。
     */
    static final int MAX_EVIDENCE_SPAN_LINES = 30;

    private static final Pattern SHA_PATTERN = Pattern.compile("^[0-9a-f]{40}$");
    private static final Map<String, String> EXPECTED_REPO_COMMITS = Map.of(
            "brettwooldridge/HikariCP", "afbb9ddb9ddbf39598e3e03af4cb868c4471d063",
            "google/gson", "ecaa57114f3cc51e091d6699c0d82cd2c84a3a7f",
            "mybatis/mybatis-3", "bd58d4b1e338c51ea621bba0a00c8b3d1816bc54"
    );

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final JavaAstCodeParser javaAstCodeParser = new JavaAstCodeParser();

    @Test
    void shouldValidate60QuestionsStructureDistributionAndEvidencesOffline() {
        RetrievalEvalDataset.DatasetDocument doc = RetrievalEvalDataset.load(objectMapper);
        assertThat(doc.schemaVersion()).isNotBlank();
        assertThat(doc.repositories()).hasSize(3);
        assertThat(doc.questions()).hasSize(60);

        Map<String, RetrievalEvalDataset.RepoTarget> repoMap = RetrievalEvalDataset.indexRepositories(doc);
        assertThat(repoMap.keySet()).containsExactlyInAnyOrderElementsOf(EXPECTED_REPO_COMMITS.keySet());
        for (Map.Entry<String, String> entry : EXPECTED_REPO_COMMITS.entrySet()) {
            RetrievalEvalDataset.RepoTarget target = repoMap.get(entry.getKey());
            assertThat(target).isNotNull();
            assertThat(target.commitSha()).isEqualTo(entry.getValue());
            assertThat(target.repoId()).isNotNull().isPositive();
            assertThat(target.localDir()).startsWith("work/eval/");
        }

        Set<String> seenIds = new HashSet<>();
        Set<String> seenQuestions = new HashSet<>();
        Map<String, Integer> perRepoCount = new HashMap<>();
        Map<String, Map<RetrievalEvalDataset.QuestionCategory, Integer>> perRepoCategoryCount = new HashMap<>();

        for (RetrievalEvalDataset.EvalQuestion q : doc.questions()) {
            assertThat(seenIds.add(q.id())).as("题目 ID 不得重复: %s", q.id()).isTrue();
            assertThat(q.question()).as("问题正文非空: %s", q.id()).isNotBlank();
            assertThat(seenQuestions.add(q.question().trim()))
                    .as("问题正文不得重复: %s", q.id()).isTrue();
            assertThat(EXPECTED_REPO_COMMITS).containsKey(q.repoKey());
            assertThat(SHA_PATTERN.matcher(q.commitSha()).matches())
                    .as("commitSha 应为 40 位十六进制: %s", q.id()).isTrue();
            assertThat(q.commitSha())
                    .as("题目 commitSha 须与仓库固定 SHA 一致: %s", q.id())
                    .isEqualTo(EXPECTED_REPO_COMMITS.get(q.repoKey()));
            assertThat(q.category()).as("题型分类非空: %s", q.id()).isNotNull();
            assertThat(q.evidences()).as("证据列表非空: %s", q.id()).isNotEmpty();

            Set<String> evidenceIds = new HashSet<>();
            Set<String> requiredFiles = new HashSet<>();
            for (RetrievalEvalDataset.EvidenceSpec ev : q.evidences()) {
                assertThat(evidenceIds.add(ev.evidenceId()))
                        .as("题内 evidenceId 不得重复: %s -> %s", q.id(), ev.evidenceId()).isTrue();
                assertThat(ev.filePath()).as("filePath 非空: %s", q.id()).isNotBlank();
                assertThat(ev.filePath()).doesNotContain("\\").doesNotStartWith("/");
                assertThat(GitTreeSourceLoader.isMainJavaSourcePath(ev.filePath()))
                        .as("证据路径须位于主源码 src/main/java/*.java: %s -> %s", q.id(), ev.filePath())
                        .isTrue();
                assertThat(ev.startLine()).as("startLine >= 1: %s", q.id()).isGreaterThanOrEqualTo(1);
                assertThat(ev.endLine()).as("endLine >= startLine: %s", q.id()).isGreaterThanOrEqualTo(ev.startLine());
                int spanLines = ev.endLine() - ev.startLine() + 1;
                assertThat(spanLines)
                        .as("证据行区间须收紧为核心行为区间（<= %d 行）: %s/%s (%d-%d)",
                                MAX_EVIDENCE_SPAN_LINES, q.id(), ev.evidenceId(), ev.startLine(), ev.endLine())
                        .isLessThanOrEqualTo(MAX_EVIDENCE_SPAN_LINES);
                assertThat(ev.symbolName()).as("symbolName 非空: %s", q.id()).isNotBlank();
                assertThat(ev.expectedSnippet()).as("expectedSnippet 非空: %s", q.id()).isNotBlank();
                if (ev.required()) {
                    requiredFiles.add(ev.filePath());
                }
            }

            assertThat(q.requiredEvidences())
                    .as("每题至少包含 1 条必需证据: %s", q.id())
                    .isNotEmpty();
            if (q.category() == RetrievalEvalDataset.QuestionCategory.CROSS_FILE) {
                assertThat(requiredFiles)
                        .as("跨文件题须至少包含 2 个不同文件的必需证据: %s", q.id())
                        .hasSizeGreaterThanOrEqualTo(2);
            }

            perRepoCount.merge(q.repoKey(), 1, Integer::sum);
            perRepoCategoryCount
                    .computeIfAbsent(q.repoKey(), k -> new EnumMap<>(RetrievalEvalDataset.QuestionCategory.class))
                    .merge(q.category(), 1, Integer::sum);
        }

        // 每仓严格 20 题，分类分布严格 4/6/4/4/2
        for (String repoKey : EXPECTED_REPO_COMMITS.keySet()) {
            assertThat(perRepoCount.get(repoKey)).as("每仓题目总数应为 20: %s", repoKey).isEqualTo(20);
            Map<RetrievalEvalDataset.QuestionCategory, Integer> cats = perRepoCategoryCount.get(repoKey);
            assertThat(cats.get(RetrievalEvalDataset.QuestionCategory.EXACT_SYMBOL))
                    .as("精确符号题数量: %s", repoKey).isEqualTo(4);
            assertThat(cats.get(RetrievalEvalDataset.QuestionCategory.NATURAL_SEMANTIC))
                    .as("自然语义题数量: %s", repoKey).isEqualTo(6);
            assertThat(cats.get(RetrievalEvalDataset.QuestionCategory.WORKFLOW))
                    .as("流程题数量: %s", repoKey).isEqualTo(4);
            assertThat(cats.get(RetrievalEvalDataset.QuestionCategory.CROSS_FILE))
                    .as("跨文件题数量: %s", repoKey).isEqualTo(4);
            assertThat(cats.get(RetrievalEvalDataset.QuestionCategory.EXCEPTION_BOUNDARY))
                    .as("异常边界题数量: %s", repoKey).isEqualTo(2);
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "codepulse.retrieval.eval.verifyTree", matches = "true")
    void shouldVerifyAllEvidencesAgainstRealLocalGitTrees() {
        RetrievalEvalDataset.DatasetDocument doc = RetrievalEvalDataset.load(objectMapper);
        Map<String, RetrievalEvalDataset.RepoTarget> repoMap = RetrievalEvalDataset.indexRepositories(doc);

        for (RetrievalEvalDataset.RepoTarget repo : doc.repositories()) {
            Path repoDir = Path.of(repo.localDir());
            assertThat(GitTreeSourceLoader.isLocalGitRepoAvailable(repoDir))
                    .as("显式启用真实树校验时本地仓库必须存在: %s", repoDir.toAbsolutePath())
                    .isTrue();
        }

        Map<String, List<String>> fileLineCache = new HashMap<>();
        Map<String, List<ParsedCodeChunk>> astChunkCache = new HashMap<>();
        int verifiedEvidences = 0;

        for (RetrievalEvalDataset.EvalQuestion q : doc.questions()) {
            RetrievalEvalDataset.RepoTarget repo = repoMap.get(q.repoKey());
            Path repoDir = Path.of(repo.localDir());
            for (RetrievalEvalDataset.EvidenceSpec ev : q.evidences()) {
                String cacheKey = repo.repoKey() + "@" + q.commitSha() + ":" + ev.filePath();
                List<String> lines = fileLineCache.computeIfAbsent(cacheKey, k -> {
                    Optional<List<String>> opt = GitTreeSourceLoader.readFileLinesAtCommit(
                            repoDir, q.commitSha(), ev.filePath());
                    assertThat(opt)
                            .as("目标 Commit 中必须存在文件: q=%s, repo=%s, sha=%s, file=%s",
                                    q.id(), repo.repoKey(), q.commitSha(), ev.filePath())
                            .isPresent();
                    return opt.get();
                });

                assertThat(ev.endLine())
                        .as("证据结束行号不得超过文件总行数: q=%s, file=%s, totalLines=%d",
                                q.id(), ev.filePath(), lines.size())
                        .isLessThanOrEqualTo(lines.size());

                String slice = String.join("\n", lines.subList(ev.startLine() - 1, ev.endLine()));
                assertThat(slice)
                        .as("核心行为行区间 [%d-%d] 必须包含源码特征片段: q=%s/%s, file=%s",
                                ev.startLine(), ev.endLine(), q.id(), ev.evidenceId(), ev.filePath())
                        .contains(ev.expectedSnippet());

                // 使用生产 JavaAstCodeParser 验证该行区间严格落入声明符号（方法或类型）内部，杜绝跨方法漂移
                List<ParsedCodeChunk> astChunks = astChunkCache.computeIfAbsent(cacheKey, k ->
                        javaAstCodeParser.parse(ev.filePath(), String.join("\n", lines)).orElse(List.of()));
                boolean enclosedInDeclaredSymbol = astChunks.stream().anyMatch(chunk ->
                        (ev.symbolName().equals(chunk.symbolName())
                                || (chunk.qualifiedName() != null && chunk.qualifiedName().contains(ev.symbolName())))
                                && chunk.startLine() <= ev.startLine()
                                && chunk.endLine() >= ev.endLine());
                assertThat(enclosedInDeclaredSymbol)
                        .as("证据区间 [%d-%d] 必须完整落入声明符号 %s 的 AST 范围内（不得跨无关方法）: q=%s/%s, file=%s",
                                ev.startLine(), ev.endLine(), ev.symbolName(), q.id(), ev.evidenceId(), ev.filePath())
                        .isTrue();

                verifiedEvidences++;
            }
        }

        assertThat(verifiedEvidences).isGreaterThanOrEqualTo(60);
    }
}

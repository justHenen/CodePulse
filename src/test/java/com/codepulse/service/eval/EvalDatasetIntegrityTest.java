package com.codepulse.service.eval;

import com.codepulse.service.review.GitHubPrClient;
import com.codepulse.service.review.UnifiedDiffParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实开源 Java PR 评测数据集离线完整性与防答案泄漏校验测试（不联网、不调用大模型）。
 */
class EvalDatasetIntegrityTest {

    private static final Set<String> ALLOWED_LICENSES = Set.of("Apache-2.0", "MIT");
    private static final Pattern SHA_PATTERN = Pattern.compile("^[0-9a-f]{40}$");
    private static final Pattern GITHUB_COMMIT_URL_PATTERN =
            Pattern.compile("^https://github\\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+/commit/[0-9a-f]{40}$");

    /**
     * 答案泄漏词正则（严格采用词边界，避免误伤 Java 代码中合法的 {@code prefix}/{@code suffix}/{@code debug}/{@code fixture}）。
     */
    static final Pattern LEAK_WORD_PATTERN = Pattern.compile(
            "(?i)\\b(fix|fixed|fixes|fixing|bug|bugs|bugfix|hotfix|issue|issues|cve|regression)\\b|#[0-9]+|\\bgh-[0-9]+\\b|\\bio-[0-9]+\\b"
    );

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final UnifiedDiffParser diffParser = new UnifiedDiffParser();

    @Test
    void shouldLoadCompleteDatasetWithValidMetadataAndLicenses() {
        List<EvalDatasetLoader.EvalCase> cases = EvalDatasetLoader.loadDataset(objectMapper);
        assertThat(cases).hasSize(45);

        long defectCount = cases.stream().filter(c -> c.type() == EvalDatasetLoader.CaseType.DEFECT).count();
        long cleanCount = cases.stream().filter(c -> c.type() == EvalDatasetLoader.CaseType.CLEAN).count();
        long crossFileDefects = cases.stream()
                .filter(c -> c.type() == EvalDatasetLoader.CaseType.DEFECT && c.crossFile())
                .count();

        assertThat(defectCount).isEqualTo(30);
        assertThat(cleanCount).isEqualTo(15);
        assertThat(crossFileDefects).isGreaterThanOrEqualTo(20);

        Set<String> seenIds = new HashSet<>();
        for (EvalDatasetLoader.EvalCase c : cases) {
            assertThat(seenIds.add(c.id())).as("重复样例 ID: %s", c.id()).isTrue();
            assertThat(c.repo()).as("repo 格式合法: %s", c.id()).contains("/");
            assertThat(ALLOWED_LICENSES).as("license 白名单: %s", c.id()).contains(c.license());
            assertThat(SHA_PATTERN.matcher(c.commitSha()).matches())
                    .as("commitSha 应为 40 位十六进制: %s", c.id()).isTrue();
            assertThat(SHA_PATTERN.matcher(c.baseCommitSha()).matches())
                    .as("baseCommitSha 应为 40 位十六进制: %s", c.id()).isTrue();
            assertThat(GITHUB_COMMIT_URL_PATTERN.matcher(c.originalUrl()).matches())
                    .as("originalUrl 格式合法: %s", c.id()).isTrue();
            assertThat(c.neutralTitle()).as("neutralTitle 非空: %s", c.id()).isNotBlank();
            assertThat(c.neutralDescription()).as("neutralDescription 非空: %s", c.id()).isNotBlank();
            assertThat(c.rootCause()).as("rootCause 非空: %s", c.id()).isNotBlank();
            assertThat(c.patchFile()).as("patchFile 非空: %s", c.id()).startsWith("patches/").endsWith(".patch");

            if (c.type() == EvalDatasetLoader.CaseType.DEFECT) {
                // 正向 Bug-Inducing 缺陷样例：基线为引入提交的父提交，Diff 为父提交 -> 引入提交（零基线修复泄漏）
                assertThat(c.baseCommitSha())
                        .as("正向 DEFECT 样例基线必须为父提交而非提交自身: %s", c.id())
                        .isNotEqualTo(c.commitSha());
                assertThat(c.expectedLocations())
                        .as("DEFECT 样例必须至少有 1 处期望位置: %s", c.id())
                        .isNotEmpty();
            } else {
                // 正向正常提交样例：基线为父提交，Diff 为父提交 -> 正常提交
                assertThat(c.baseCommitSha())
                        .as("CLEAN 样例基线应为父提交而非提交自身: %s", c.id())
                        .isNotEqualTo(c.commitSha());
                assertThat(c.expectedLocations())
                        .as("CLEAN 样例不应包含期望缺陷位置: %s", c.id())
                        .isEmpty();
            }

            String patch = EvalDatasetLoader.loadPatchContent(c);
            assertThat(patch).as("patch 文件非空: %s", c.id()).isNotBlank();
        }
    }

    @Test
    void shouldParseAllPatchesCleanlyAndAlignDefectExpectedLocationsWithDiffHunks() {
        List<EvalDatasetLoader.EvalCase> cases = EvalDatasetLoader.loadDataset(objectMapper);

        for (EvalDatasetLoader.EvalCase c : cases) {
            String patch = EvalDatasetLoader.loadPatchContent(c);
            List<GitHubPrClient.GitHubPrFile> rawFiles = EvalDatasetLoader.parseGitPatchToPrFiles(patch);
            assertThat(rawFiles).as("拆解后的变更文件列表非空: %s", c.id()).isNotEmpty();

            List<UnifiedDiffParser.ParsedDiffFile> parsedFiles = diffParser.parseFiles(rawFiles);
            assertThat(parsedFiles).as("UnifiedDiffParser 解析结果非空: %s", c.id()).isNotEmpty();

            for (UnifiedDiffParser.ParsedDiffFile pf : parsedFiles) {
                assertThat(pf.skipped()).as("评测补丁不应包含跳过文件: %s -> %s", c.id(), pf.filePath()).isFalse();
                assertThat(pf.hunks()).as("每个补丁文件应有至少 1 个 Hunk: %s -> %s", c.id(), pf.filePath()).isNotEmpty();

                String lowerPath = pf.filePath().toLowerCase(Locale.ROOT);
                assertThat(lowerPath)
                        .as("补丁中不得混入测试或文档文件: %s -> %s", c.id(), pf.filePath())
                        .doesNotContain("/src/test/")
                        .doesNotStartWith("src/test/")
                        .doesNotContain("changelog")
                        .doesNotEndWith(".md");
            }

            if (c.type() == EvalDatasetLoader.CaseType.DEFECT) {
                for (EvalDatasetLoader.ExpectedLocation expected : c.expectedLocations()) {
                    assertThat(expected.startLine()).isGreaterThanOrEqualTo(1);
                    assertThat(expected.endLine()).isGreaterThanOrEqualTo(expected.startLine());

                    UnifiedDiffParser.ParsedDiffFile targetFile = parsedFiles.stream()
                            .filter(pf -> pf.filePath().equals(expected.filePath()))
                            .findFirst()
                            .orElse(null);
                    assertThat(targetFile)
                            .as("期望缺陷文件必须存在于 Diff 中: case=%s, file=%s", c.id(), expected.filePath())
                            .isNotNull();

                    boolean insideHunk = targetFile.hunks().stream().anyMatch(hunk -> {
                        int hunkStart = hunk.newStartLine();
                        int hunkEnd = hunkStart + Math.max(1, hunk.newLineCount()) - 1;
                        return expected.startLine() >= hunkStart && expected.endLine() <= hunkEnd;
                    });
                    assertThat(insideHunk)
                            .as("期望行号 [%d..%d] 必须落在 Diff Hunk 新文件行号范围内: case=%s, file=%s",
                                    expected.startLine(), expected.endLine(), c.id(), expected.filePath())
                            .isTrue();
                }
            }
        }
    }

    @Test
    void shouldContainNoLeakWordsInTitlesDescriptionsOrPatches() {
        // 先验证防泄漏正则不会误杀常见合法代码标识符，且能准确命中真实泄漏词
        assertThat(findLeakMatch("prefix suffix debug fixture configurable")).isNull();
        assertThat(findLeakMatch("fix NPE in parser")).isEqualTo("fix");
        assertThat(findLeakMatch("resolves issue #1234")).isEqualTo("issue");
        assertThat(findLeakMatch("CVE-2025-12345 mitigation")).isEqualTo("CVE");
        assertThat(findLeakMatch("see gh-3917 for details")).isEqualTo("gh-3917");

        List<EvalDatasetLoader.EvalCase> cases = EvalDatasetLoader.loadDataset(objectMapper);
        for (EvalDatasetLoader.EvalCase c : cases) {
            assertThat(findLeakMatch(c.neutralTitle()))
                    .as("neutralTitle 不得包含泄漏词: %s -> %s", c.id(), c.neutralTitle())
                    .isNull();
            assertThat(findLeakMatch(c.neutralDescription()))
                    .as("neutralDescription 不得包含泄漏词: %s -> %s", c.id(), c.neutralDescription())
                    .isNull();

            String patch = EvalDatasetLoader.loadPatchContent(c);
            assertThat(findLeakMatch(patch))
                    .as("patch 内容不得包含答案泄漏词或 issue 编号: %s", c.id())
                    .isNull();
        }
    }

    private String findLeakMatch(String text) {
        if (text == null || text.isEmpty()) {
            return null;
        }
        Matcher matcher = LEAK_WORD_PATTERN.matcher(text);
        return matcher.find() ? matcher.group() : null;
    }
}

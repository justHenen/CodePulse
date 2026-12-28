package com.codepulse.service.eval;

import com.codepulse.service.review.GitHubPrClient;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 真实开源 Java PR 评测数据集加载器与标准 {@code git diff} 补丁拆解工具。
 * <p>
 * 负责读取 {@code src/test/resources/eval/dataset.json} 与 {@code patches/*.patch}，
 * 并将多文件 {@code git diff} 文本拆解为与 {@link GitHubPrClient} 一致的
 * {@link GitHubPrClient.GitHubPrFile} / {@link GitHubPrClient.GitHubPrData} 结构，
 * 直接交由生产 {@link com.codepulse.service.review.UnifiedDiffParser} 解析。
 */
public final class EvalDatasetLoader {

    public static final String DATASET_RESOURCE_PATH = "eval/dataset.json";
    private static final String EVAL_RESOURCE_PREFIX = "eval/";

    private static final Pattern DIFF_GIT_HEADER = Pattern.compile("^diff --git a/(.+) b/(.+)$");
    private static final TypeReference<List<EvalCase>> CASE_LIST_TYPE = new TypeReference<>() {
    };

    private EvalDatasetLoader() {
    }

    /**
     * 从测试类路径加载全部真实评测样例元数据。
     *
     * @param objectMapper JSON 反序列化器
     * @return 评测样例列表
     */
    public static List<EvalCase> loadDataset(ObjectMapper objectMapper) {
        try (InputStream is = EvalDatasetLoader.class.getClassLoader().getResourceAsStream(DATASET_RESOURCE_PATH)) {
            if (is == null) {
                throw new IllegalStateException("未在 classpath 找到评测数据集元数据: " + DATASET_RESOURCE_PATH);
            }
            return objectMapper.readValue(is, CASE_LIST_TYPE);
        } catch (IOException ex) {
            throw new IllegalStateException("读取评测数据集元数据失败: " + ex.getMessage(), ex);
        }
    }

    /**
     * 读取单个样例对应的标准 Unified Diff 补丁全文。
     *
     * @param evalCase 评测样例
     * @return 补丁文本
     */
    public static String loadPatchContent(EvalCase evalCase) {
        String resourcePath = EVAL_RESOURCE_PREFIX + evalCase.patchFile();
        try (InputStream is = EvalDatasetLoader.class.getClassLoader().getResourceAsStream(resourcePath)) {
            if (is == null) {
                throw new IllegalStateException("未在 classpath 找到补丁文件: " + resourcePath);
            }
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("读取补丁文件失败: " + resourcePath, ex);
        }
    }

    /**
     * 将标准多文件 {@code git diff} 文本拆解为逐文件 {@link GitHubPrClient.GitHubPrFile} 列表。
     * <p>
     * 保留每个文件的路径、旧路径、变更状态（added/removed/renamed/modified）、增删行数以及
     * 从首个 {@code @@} Hunk 头开始的补丁正文，确保与 GitHub PR API 返回的字段语义一致。
     *
     * @param rawGitDiff 标准 {@code git diff} 全文
     * @return 逐文件补丁载荷列表
     */
    public static List<GitHubPrClient.GitHubPrFile> parseGitPatchToPrFiles(String rawGitDiff) {
        if (rawGitDiff == null || rawGitDiff.isBlank()) {
            return List.of();
        }
        String[] lines = rawGitDiff.split("\\r?\\n");
        List<GitHubPrClient.GitHubPrFile> files = new ArrayList<>();

        String oldPath = null;
        String newPath = null;
        String status = "modified";
        int additions = 0;
        int deletions = 0;
        boolean inHunks = false;
        StringBuilder patchBuilder = new StringBuilder();

        for (String line : lines) {
            Matcher headerMatcher = DIFF_GIT_HEADER.matcher(line);
            if (headerMatcher.matches()) {
                if (newPath != null) {
                    files.add(buildPrFile(oldPath, newPath, status, additions, deletions, patchBuilder.toString()));
                }
                oldPath = headerMatcher.group(1).trim();
                newPath = headerMatcher.group(2).trim();
                status = "modified";
                additions = 0;
                deletions = 0;
                inHunks = false;
                patchBuilder.setLength(0);
                continue;
            }
            if (newPath == null) {
                continue;
            }

            if (!inHunks) {
                if (line.startsWith("new file mode ")) {
                    status = "added";
                    continue;
                }
                if (line.startsWith("deleted file mode ")) {
                    status = "removed";
                    continue;
                }
                if (line.startsWith("rename from ")) {
                    status = "renamed";
                    oldPath = line.substring("rename from ".length()).trim();
                    continue;
                }
                if (line.startsWith("rename to ")) {
                    status = "renamed";
                    newPath = line.substring("rename to ".length()).trim();
                    continue;
                }
                if (line.startsWith("@@ ")) {
                    inHunks = true;
                } else {
                    continue;
                }
            }

            if (patchBuilder.length() > 0) {
                patchBuilder.append('\n');
            }
            patchBuilder.append(line);
            if (line.startsWith("+") && !line.startsWith("+++")) {
                additions++;
            } else if (line.startsWith("-") && !line.startsWith("---")) {
                deletions++;
            }
        }

        if (newPath != null) {
            files.add(buildPrFile(oldPath, newPath, status, additions, deletions, patchBuilder.toString()));
        }
        return files;
    }

    /**
     * 基于脱敏后的评测样例元数据与拆解后的变更文件列表构造无泄漏的 {@link GitHubPrClient.GitHubPrData}。
     *
     * @param evalCase 评测样例
     * @param files    拆解后的变更文件列表
     * @param prNumber 虚拟 PR 编号（仅用于日志标识）
     * @return 供 {@link com.codepulse.service.review.PrReviewEngine} 使用的 PR 数据对象
     */
    public static GitHubPrClient.GitHubPrData buildPrData(EvalCase evalCase,
                                                          List<GitHubPrClient.GitHubPrFile> files,
                                                          int prNumber) {
        String[] ownerRepo = evalCase.repo().split("/", 2);
        String owner = ownerRepo.length > 0 ? ownerRepo[0] : "eval";
        String repoName = ownerRepo.length > 1 ? ownerRepo[1] : evalCase.repo();

        int totalAdditions = 0;
        int totalDeletions = 0;
        for (GitHubPrClient.GitHubPrFile f : files) {
            totalAdditions += f.additions();
            totalDeletions += f.deletions();
        }

        return new GitHubPrClient.GitHubPrData(
                owner,
                repoName,
                evalCase.repo(),
                prNumber,
                "https://github.com/" + evalCase.repo() + "/pull/" + prNumber,
                evalCase.neutralTitle(),
                evalCase.neutralDescription(),
                "open",
                "contributor",
                "main",
                "eval/" + evalCase.id().toLowerCase(),
                evalCase.baseCommitSha(),
                "eval-head-" + evalCase.id().toLowerCase(),
                totalAdditions,
                totalDeletions,
                files.size(),
                false,
                List.copyOf(files)
        );
    }

    private static GitHubPrClient.GitHubPrFile buildPrFile(String oldPath,
                                                           String newPath,
                                                           String status,
                                                           int additions,
                                                           int deletions,
                                                           String patch) {
        String filename = "removed".equals(status) ? oldPath : newPath;
        String previousFilename = "renamed".equals(status) ? oldPath : null;
        return new GitHubPrClient.GitHubPrFile(
                filename,
                previousFilename,
                status,
                additions,
                deletions,
                additions + deletions,
                patch
        );
    }

    /**
     * 样例类型：缺陷样例（反向 bug 修复）或正常变更样例（正向重构/特性）。
     */
    public enum CaseType {
        DEFECT,
        CLEAN
    }

    /**
     * 缺陷在 PR 新文件中的标准期望位置（1-based 闭区间）。
     */
    public record ExpectedLocation(
            String filePath,
            int startLine,
            int endLine
    ) {
    }

    /**
     * 单个真实开源 PR 评测样例元数据。
     */
    public record EvalCase(
            String id,
            String repo,
            String license,
            String commitSha,
            String baseCommitSha,
            String originalUrl,
            String neutralTitle,
            String neutralDescription,
            String rootCause,
            List<ExpectedLocation> expectedLocations,
            boolean crossFile,
            CaseType type,
            boolean needsReview,
            String patchFile
    ) {
    }
}

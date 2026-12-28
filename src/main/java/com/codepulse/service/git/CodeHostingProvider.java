package com.codepulse.service.git;

import com.codepulse.service.review.GitHubPrClient;

import java.nio.file.Path;

/**
 * 可扩展代码托管平台抽象接口（策略模式 SPI）。
 * <p>
 * 只收敛上层索引管道与 PR 审查管道真正依赖的两类底层能力：
 * <ol>
 *     <li>仓库元数据解析、远程 HEAD 探测与受控浅克隆；</li>
 *     <li>Pull Request / Merge Request 元信息与标准 Unified Diff 拉取。</li>
 * </ol>
 * 当前默认落地 GitHub 实现（{@link GitHubHostingProvider}）；后续扩展 GitLab / Gitea / 自建内网托管时，
 * 仅需新增实现类注册为 Spring Bean 并在 {@code codepulse.hosting.allowed-hosts} 登记主机白名单，
 * 上层 AST 解析、混合检索、PR Agent 审查链路无需修改任何业务代码。
 */
public interface CodeHostingProvider {

    /**
     * 返回平台唯一标识（如 {@code github}，后续可扩展 {@code gitlab / gitea}）。
     *
     * @return 小写平台标识
     */
    String platformId();

    /**
     * 校验并解析目标仓库地址。
     *
     * @param repoUrl 客户端提交的原始仓库 URL
     * @return 平台无关规范仓库坐标
     */
    ParsedRepoRef parseAndValidateRepoUrl(String repoUrl);

    /**
     * 校验并解析目标 PR/MR 地址。
     *
     * @param prUrl 客户端提交的原始 PR/MR URL
     * @return 平台无关规范 PR 坐标
     */
    ParsedPrRef parseAndValidatePrUrl(String prUrl);

    /**
     * 校验可选分支/标签引用名。
     *
     * @param rawRef 原始分支或标签引用
     * @return 安全规范化引用（为空返回空串）
     */
    String validateOptionalRef(String rawRef);

    /**
     * 探测远程仓库目标分支与精确 HEAD Commit SHA。
     *
     * @param repo        规范化仓库坐标
     * @param optionalRef 可选目标分支/标签
     * @return 远程 HEAD 探测结果
     */
    GitRepositoryService.RemoteHeadInfo resolveRemoteHead(ParsedRepoRef repo, String optionalRef);

    /**
     * 将目标仓库按 {@code depth=1} 浅克隆至受控本地工作目录。
     *
     * @param repo      规范化仓库坐标
     * @param targetRef 目标分支或标签
     * @param jobId     任务 ID（用于隔离工作目录）
     * @return 浅克隆结果
     */
    GitRepositoryService.ClonedRepoResult shallowClone(ParsedRepoRef repo, String targetRef, String jobId);

    /**
     * 安全清理受控工作区内的本地克隆目录。
     *
     * @param localDir 本地克隆目录
     */
    void cleanupCloneDir(Path localDir);

    /**
     * 拉取远程 PR/MR 元信息与变更文件 Unified Diff 列表。
     *
     * @param pr 规范化 PR 坐标
     * @return 统一 PR 数据模型
     */
    GitHubPrClient.GitHubPrData fetchPullRequest(ParsedPrRef pr);

    /**
     * 平台无关的规范化代码仓库坐标。
     */
    record ParsedRepoRef(
            String platformId,
            String host,
            String apiBaseUrl,
            String owner,
            String repo,
            String repoKey,
            String canonicalUrl,
            String cloneUrl
    ) {
        /**
         * 转换为 GitHub 兼容结构供现有 JGit 客户端使用。
         */
        public GitHubUrlValidator.ParsedGitHubRepo toGitHubRepo() {
            return new GitHubUrlValidator.ParsedGitHubRepo(
                    owner, repo, repoKey, canonicalUrl, cloneUrl, host, apiBaseUrl);
        }
    }

    /**
     * 平台无关的规范化 PR / MR 坐标。
     */
    record ParsedPrRef(
            String platformId,
            String host,
            String apiBaseUrl,
            String owner,
            String repo,
            String repoKey,
            int prNumber,
            String canonicalPrUrl,
            String canonicalRepoUrl
    ) {
        /**
         * 转换为 GitHub 兼容结构供现有 GitHub REST 客户端使用。
         */
        public GitHubUrlValidator.ParsedGitHubPr toGitHubPr() {
            return new GitHubUrlValidator.ParsedGitHubPr(
                    owner, repo, repoKey, prNumber, canonicalPrUrl, canonicalRepoUrl, host, apiBaseUrl);
        }
    }
}

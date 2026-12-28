package com.codepulse.service.git;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.exception.BusinessException;
import com.codepulse.util.PathSafetyUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.jgit.api.CloneCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.LsRemoteCommand;
import org.eclipse.jgit.api.TransportConfigCallback;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.Transport;
import org.eclipse.jgit.transport.TransportHttp;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.eclipse.jgit.transport.http.HttpConnection;
import org.eclipse.jgit.transport.http.JDKHttpConnectionFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 基于 Eclipse JGit 的 GitHub 远程引用探测与浅克隆服务。
 * <p>
 * 仅接受经 {@link GitHubUrlValidator} 校验通过的规范 GitHub HTTPS 地址，
 * 使用 {@code depth=1} 浅克隆并禁用子模块拉取，控制网络与磁盘开销并隔离本地工作目录。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GitRepositoryService {

    /**
     * 应用核心配置（构造器注入）。
     */
    private final CodePulseProperties properties;

    /**
     * 通过 JGit {@code ls-remote} 探测远程仓库目标分支与精确 HEAD Commit SHA（无需下载仓库源码）。
     *
     * @param repo        规范化后的 GitHub 仓库信息
     * @param optionalRef 可选目标分支或标签名（为空时自动解析远程默认分支）
     * @return 解析得到的目标分支名与 40 位 Commit SHA
     */
    public RemoteHeadInfo resolveRemoteHead(GitHubUrlValidator.ParsedGitHubRepo repo, String optionalRef) {
        int timeoutSeconds = Math.max(10, properties.getGithub().getCloneTimeoutSeconds());
        try {
            LsRemoteCommand cmd = Git.lsRemoteRepository()
                    .setRemote(repo.cloneUrl())
                    .setTimeout(timeoutSeconds);
            applyAuthAndTransport(cmd);

            Map<String, Ref> refs = cmd.callAsMap();
            if (refs == null || refs.isEmpty()) {
                throw new BusinessException(404, "目标 GitHub 仓库为空或无法读取任何分支引用: " + repo.repoKey());
            }

            if (optionalRef != null && !optionalRef.isBlank()) {
                Ref branchRef = refs.get(Constants.R_HEADS + optionalRef);
                if (branchRef != null && branchRef.getObjectId() != null) {
                    return new RemoteHeadInfo(optionalRef, branchRef.getObjectId().getName());
                }
                Ref tagRef = refs.get(Constants.R_TAGS + optionalRef);
                if (tagRef != null) {
                    ObjectId id = tagRef.getPeeledObjectId() != null ? tagRef.getPeeledObjectId() : tagRef.getObjectId();
                    if (id != null) {
                        return new RemoteHeadInfo(optionalRef, id.getName());
                    }
                }
                throw new BusinessException(404, "在仓库 " + repo.repoKey() + " 中未找到分支或标签: " + optionalRef);
            }

            Ref headRef = refs.get(Constants.HEAD);
            if (headRef == null || headRef.getObjectId() == null) {
                throw new BusinessException(404, "目标 GitHub 仓库未包含有效 HEAD 提交: " + repo.repoKey());
            }
            String commitSha = headRef.getObjectId().getName();
            String branchName = resolveDefaultBranchName(headRef, refs, commitSha);
            return new RemoteHeadInfo(branchName, commitSha);
        } catch (BusinessException ex) {
            throw ex;
        } catch (GitAPIException ex) {
            log.warn("JGit 远程探测失败: repo={}, reason={}", repo.repoKey(), ex.getMessage());
            throw new BusinessException(502, "无法连接或读取远程 GitHub 仓库（请确认仓库公开可见或已配置有效 GITHUB_TOKEN）: " + repo.repoKey());
        }
    }

    /**
     * 执行 {@code depth=1} JGit 浅克隆至受控本地工作目录，并读取实际检出的 Commit SHA。
     *
     * @param repo      规范化后的 GitHub 仓库信息
     * @param targetRef 目标分支或标签名
     * @param jobId     当前索引任务 ID（用于隔离并发克隆目录）
     * @return 本地克隆目录与实际检出版本信息
     */
    public ClonedRepoResult shallowClone(GitHubUrlValidator.ParsedGitHubRepo repo, String targetRef, String jobId) {
        Path workspaceRoot = resolveWorkspaceRoot();
        String safeRepoFolder = repo.owner() + "__" + repo.repo();
        Path targetDir = PathSafetyUtils.resolveSafeChild(workspaceRoot, safeRepoFolder + "/" + jobId);
        PathSafetyUtils.deleteDirectoryRecursively(targetDir);

        try {
            Files.createDirectories(targetDir.getParent());
        } catch (IOException ex) {
            throw new BusinessException(500, "创建本地克隆工作目录失败: " + ex.getMessage());
        }

        int timeoutSeconds = Math.max(15, properties.getGithub().getCloneTimeoutSeconds());
        CloneCommand cloneCommand = Git.cloneRepository()
                .setURI(repo.cloneUrl())
                .setDirectory(targetDir.toFile())
                .setDepth(1)
                .setNoTags()
                .setCloneSubmodules(false)
                .setTimeout(timeoutSeconds);

        if (targetRef != null && !targetRef.isBlank()) {
            cloneCommand.setBranch(targetRef);
            cloneCommand.setBranchesToClone(List.of(Constants.R_HEADS + targetRef));
        }
        applyAuthAndTransport(cloneCommand);

        log.info("开始 JGit 浅克隆: repo={}, ref={}, targetDir={}", repo.repoKey(), targetRef, targetDir);
        try (Git git = cloneCommand.call()) {
            ObjectId headId = git.getRepository().resolve(Constants.HEAD);
            if (headId == null) {
                throw new BusinessException(500, "浅克隆完成后无法解析 HEAD Commit SHA");
            }
            String actualCommit = headId.getName();
            String actualBranch = git.getRepository().getBranch();
            log.info("JGit 浅克隆完成: repo={}, branch={}, commit={}", repo.repoKey(), actualBranch, actualCommit);
            return new ClonedRepoResult(targetDir, actualBranch, actualCommit);
        } catch (BusinessException ex) {
            PathSafetyUtils.deleteDirectoryRecursively(targetDir);
            throw ex;
        } catch (GitAPIException | IOException ex) {
            PathSafetyUtils.deleteDirectoryRecursively(targetDir);
            log.error("JGit 浅克隆失败: repo={}, ref={}", repo.repoKey(), targetRef, ex);
            throw new BusinessException(502, "克隆远程 GitHub 仓库失败: " + sanitizeErrorMessage(ex.getMessage()));
        }
    }

    /**
     * 安全清理受控工作区内的本地克隆目录。
     *
     * @param localDir 待清理的克隆目录
     */
    public void cleanupCloneDir(Path localDir) {
        if (localDir == null) {
            return;
        }
        Path workspaceRoot = resolveWorkspaceRoot().toAbsolutePath().normalize();
        Path targetAbs = localDir.toAbsolutePath().normalize();
        if (!targetAbs.startsWith(workspaceRoot) || targetAbs.equals(workspaceRoot)) {
            log.warn("拒绝清理受控工作区之外的目录: {}", targetAbs);
            return;
        }
        PathSafetyUtils.deleteDirectoryRecursively(targetAbs);
    }

    private Path resolveWorkspaceRoot() {
        String configured = properties.getWorkspaceDir();
        if (configured == null || configured.isBlank()) {
            configured = "./work/repos";
        }
        return Path.of(configured).toAbsolutePath().normalize();
    }

    private String resolveDefaultBranchName(Ref headRef, Map<String, Ref> refs, String commitSha) {
        if (headRef.isSymbolic() && headRef.getTarget() != null) {
            String targetName = headRef.getTarget().getName();
            if (targetName.startsWith(Constants.R_HEADS)) {
                return targetName.substring(Constants.R_HEADS.length());
            }
            return targetName;
        }
        for (Map.Entry<String, Ref> entry : refs.entrySet()) {
            String name = entry.getKey();
            Ref ref = entry.getValue();
            if (name.startsWith(Constants.R_HEADS)
                    && ref.getObjectId() != null
                    && commitSha.equals(ref.getObjectId().getName())) {
                return name.substring(Constants.R_HEADS.length());
            }
        }
        return "main";
    }

    private void applyAuthAndTransport(org.eclipse.jgit.api.TransportCommand<?, ?> command) {
        String token = properties.getGithub().getToken();
        if (token != null && !token.isBlank()) {
            CredentialsProvider credentialsProvider = new UsernamePasswordCredentialsProvider("x-access-token", token.trim());
            command.setCredentialsProvider(credentialsProvider);
        }
        Proxy configuredProxy = buildConfiguredProxy();
        if (configuredProxy != null) {
            TransportConfigCallback callback = (Transport transport) -> {
                if (transport instanceof TransportHttp transportHttp) {
                    transportHttp.setHttpConnectionFactory(new FixedProxyHttpConnectionFactory(configuredProxy));
                }
            };
            command.setTransportConfigCallback(callback);
        }
    }

    private Proxy buildConfiguredProxy() {
        String proxyUrl = properties.getGithub().getProxyUrl();
        if (proxyUrl == null || proxyUrl.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(proxyUrl.trim());
            if (uri.getHost() != null && uri.getPort() > 0) {
                return new Proxy(Proxy.Type.HTTP, new InetSocketAddress(uri.getHost(), uri.getPort()));
            }
        } catch (IllegalArgumentException ex) {
            log.warn("忽略非法服务端代理配置 codepulse.github.proxy-url: {}", proxyUrl);
        }
        return null;
    }

    private String sanitizeErrorMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return "网络超时或仓库不可访问";
        }
        // 避免日志或错误消息意外透出任何认证凭据片段
        String cleaned = raw.replaceAll("https://[^@\\s]+@", "https://***@");
        return cleaned.length() > 200 ? cleaned.substring(0, 200) : cleaned;
    }

    /**
     * 仅使用服务端配置 HTTP 代理的 JGit 连接工厂。
     */
    private static final class FixedProxyHttpConnectionFactory extends JDKHttpConnectionFactory {

        private final Proxy fixedProxy;

        private FixedProxyHttpConnectionFactory(Proxy fixedProxy) {
            this.fixedProxy = fixedProxy;
        }

        @Override
        public HttpConnection create(URL url) throws IOException {
            return super.create(url, fixedProxy);
        }

        @Override
        public HttpConnection create(URL url, Proxy proxy) throws IOException {
            return super.create(url, fixedProxy);
        }
    }

    /**
     * 远程 Git 仓库 HEAD 探测结果。
     *
     * @param resolvedBranch 解析得到的分支或引用名
     * @param commitSha      40 位目标 Commit SHA
     */
    public record RemoteHeadInfo(String resolvedBranch, String commitSha) {
    }

    /**
     * JGit 本地浅克隆结果。
     *
     * @param localDir       本地克隆根目录
     * @param resolvedBranch 实际检出分支名
     * @param commitSha      实际检出 Commit SHA
     */
    public record ClonedRepoResult(Path localDir, String resolvedBranch, String commitSha) {
    }
}

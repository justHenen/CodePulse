package com.codepulse.service.git;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * GitHub 兼容仓库地址与分支引用白名单校验器（防 SSRF、防本地文件协议与防命令参数注入）。
 * <p>
 * 结合 {@link HostingHostWhitelistValidator} 管理员主机白名单，默认允许 {@code https://github.com/{owner}/{repo}}
 * 并可扩展支持管理员显式登记的 GitHub Enterprise Server 实例，严格拒绝未授权域名、内网越权、云元数据地址、
 * UserInfo 欺骗与路径穿越字符。
 */
@Component
@RequiredArgsConstructor
public class GitHubUrlValidator {

    /**
     * 合法 Owner（用户名/组织名）：1~39 位字母数字与连字符，首尾不可为连字符。
     */
    private static final Pattern OWNER_PATTERN = Pattern.compile("^[A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?$");

    /**
     * 合法仓库名：1~100 位字母数字及 {@code . _ -}。
     */
    private static final Pattern REPO_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,100}$");

    /**
     * 合法 Git 分支/标签引用白名单字符集（禁止以 {@code -} 开头防止 Git 选项注入）。
     */
    private static final Pattern REF_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._/-]{0,99}$");

    /**
     * 禁止出现在仓库 URL 中的危险控制字符与命令注入元字符。
     */
    private static final Pattern FORBIDDEN_URL_CHARS = Pattern.compile("[\\s\\x00-\\x1F\\x7F;|&$`\\\\<>()'\"@#?]");

    private final HostingHostWhitelistValidator hostWhitelistValidator;

    /**
     * 构造使用默认 {@code github.com} 白名单的校验器（便于无容器单测复用）。
     *
     * @return 默认校验器
     */
    public static GitHubUrlValidator withDefaultWhitelist() {
        return new GitHubUrlValidator(HostingHostWhitelistValidator.withDefaultProperties());
    }

    /**
     * 严格校验并规范化远程 GitHub（或白名单 GHE）仓库地址。
     *
     * @param rawUrl 客户端提交的原始仓库 URL
     * @return 规范化后的仓库解析结果
     */
    public ParsedGitHubRepo validateAndParse(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new BusinessException(400, "GitHub 仓库地址不能为空");
        }
        String trimmed = rawUrl.trim();
        if (trimmed.length() > 512) {
            throw new BusinessException(400, "GitHub 仓库地址长度超出限制");
        }
        if (FORBIDDEN_URL_CHARS.matcher(trimmed).find()) {
            throw new BusinessException(400, "GitHub 仓库地址包含非法字符，请仅提供标准 https://github.com/owner/repo 地址");
        }

        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(400, "GitHub 仓库地址格式不合法");
        }

        CodePulseProperties.AllowedHostRule rule = hostWhitelistValidator.validateAndMatchHost(uri);
        if (!"github".equalsIgnoreCase(rule.getPlatform())) {
            throw new BusinessException(400, "主机 " + uri.getHost() + " 不属于 GitHub 兼容托管平台");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new BusinessException(400, "仓库地址不支持查询参数或锚点片段");
        }

        String rawPath = uri.getRawPath();
        if (rawPath == null || rawPath.isBlank()) {
            throw new BusinessException(400, "GitHub 仓库地址缺少 owner/repo 路径");
        }
        String lowerRawPath = rawPath.toLowerCase(Locale.ROOT);
        if (lowerRawPath.contains("..") || lowerRawPath.contains("%2e")
                || lowerRawPath.contains("%2f") || lowerRawPath.contains("%5c")) {
            throw new BusinessException(400, "仓库路径包含非法穿越序列");
        }

        String cleanPath = stripOuterSlashes(rawPath);
        String[] segments = cleanPath.split("/");
        if (segments.length != 2) {
            throw new BusinessException(400, "GitHub 仓库地址必须严格符合 https://{host}/{owner}/{repo} 格式");
        }

        String owner = segments[0];
        String repoSegment = segments[1];
        if (repoSegment.endsWith(".git")) {
            repoSegment = repoSegment.substring(0, repoSegment.length() - 4);
        }

        validateOwnerAndRepo(owner, repoSegment);

        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String hostAuthority = buildAuthority(scheme, uri.getHost().toLowerCase(Locale.ROOT), uri.getPort());
        String repoKey = (owner + "/" + repoSegment).toLowerCase(Locale.ROOT);
        String canonicalUrl = scheme + "://" + hostAuthority + "/" + owner + "/" + repoSegment;
        String cloneUrl = canonicalUrl + ".git";
        return new ParsedGitHubRepo(owner, repoSegment, repoKey, canonicalUrl, cloneUrl,
                uri.getHost().toLowerCase(Locale.ROOT), rule.getApiBaseUrl());
    }

    /**
     * 严格校验并规范化远程 GitHub（或白名单 GHE）Pull Request 地址（防 SSRF 与命令注入）。
     *
     * @param rawPrUrl 客户端提交的原始 PR URL
     * @return 规范化后的 PR 解析结果
     */
    public ParsedGitHubPr validateAndParsePrUrl(String rawPrUrl) {
        if (rawPrUrl == null || rawPrUrl.isBlank()) {
            throw new BusinessException(400, "GitHub PR 地址不能为空");
        }
        String trimmed = rawPrUrl.trim();
        if (trimmed.length() > 512) {
            throw new BusinessException(400, "GitHub PR 地址长度超出限制");
        }
        if (FORBIDDEN_URL_CHARS.matcher(trimmed).find()) {
            throw new BusinessException(400, "GitHub PR 地址包含非法字符，请提供标准 https://github.com/owner/repo/pull/123 地址");
        }

        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(400, "GitHub PR 地址格式不合法");
        }

        CodePulseProperties.AllowedHostRule rule = hostWhitelistValidator.validateAndMatchHost(uri);
        if (!"github".equalsIgnoreCase(rule.getPlatform())) {
            throw new BusinessException(400, "主机 " + uri.getHost() + " 不属于 GitHub 兼容托管平台");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new BusinessException(400, "PR 地址不支持查询参数或锚点片段");
        }

        String rawPath = uri.getRawPath();
        if (rawPath == null || rawPath.isBlank()) {
            throw new BusinessException(400, "GitHub PR 地址缺少路径信息");
        }
        String lowerRawPath = rawPath.toLowerCase(Locale.ROOT);
        if (lowerRawPath.contains("..") || lowerRawPath.contains("%2e")
                || lowerRawPath.contains("%2f") || lowerRawPath.contains("%5c")) {
            throw new BusinessException(400, "PR 路径包含非法穿越序列");
        }

        String cleanPath = stripOuterSlashes(rawPath);
        String[] segments = cleanPath.split("/");
        boolean validSegmentCount = segments.length == 4
                || (segments.length == 5 && ("files".equals(segments[4]) || "commits".equals(segments[4])));
        if (!validSegmentCount || !"pull".equals(segments[2])) {
            throw new BusinessException(400, "GitHub PR 地址必须严格符合 https://{host}/{owner}/{repo}/pull/{number} 格式");
        }

        String owner = segments[0];
        String repoSegment = segments[1];
        validateOwnerAndRepo(owner, repoSegment);

        int prNumber;
        try {
            if (!segments[3].matches("^[1-9][0-9]{0,8}$")) {
                throw new NumberFormatException("invalid pr number");
            }
            prNumber = Integer.parseInt(segments[3]);
        } catch (NumberFormatException ex) {
            throw new BusinessException(400, "GitHub PR 编号必须为正整数: " + segments[3]);
        }

        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String hostAuthority = buildAuthority(scheme, uri.getHost().toLowerCase(Locale.ROOT), uri.getPort());
        String repoKey = (owner + "/" + repoSegment).toLowerCase(Locale.ROOT);
        String canonicalRepoUrl = scheme + "://" + hostAuthority + "/" + owner + "/" + repoSegment;
        String canonicalPrUrl = canonicalRepoUrl + "/pull/" + prNumber;
        return new ParsedGitHubPr(owner, repoSegment, repoKey, prNumber, canonicalPrUrl, canonicalRepoUrl,
                uri.getHost().toLowerCase(Locale.ROOT), rule.getApiBaseUrl());
    }

    /**
     * 校验可选目标分支或标签引用名称（为空时表示自动解析远程默认分支）。
     *
     * @param rawRef 客户端提交的分支/标签名
     * @return 校验后的安全引用名（若未填写返回空串）
     */
    public String validateOptionalRef(String rawRef) {
        if (rawRef == null || rawRef.isBlank()) {
            return "";
        }
        String ref = rawRef.trim();
        if (!REF_PATTERN.matcher(ref).matches()
                || ref.contains("..")
                || ref.contains("//")
                || ref.contains("@{")
                || ref.endsWith("/")
                || ref.endsWith(".")
                || ref.endsWith(".lock")) {
            throw new BusinessException(400, "目标分支或引用名格式不合法: " + ref);
        }
        return ref;
    }

    private void validateOwnerAndRepo(String owner, String repoSegment) {
        if (!OWNER_PATTERN.matcher(owner).matches()) {
            throw new BusinessException(400, "GitHub Owner 名称格式不合法: " + owner);
        }
        if (!REPO_PATTERN.matcher(repoSegment).matches()
                || ".".equals(repoSegment)
                || "..".equals(repoSegment)
                || repoSegment.contains("..")) {
            throw new BusinessException(400, "GitHub 仓库名称格式不合法: " + repoSegment);
        }
    }

    private String stripOuterSlashes(String rawPath) {
        String cleanPath = rawPath;
        if (cleanPath.startsWith("/")) {
            cleanPath = cleanPath.substring(1);
        }
        if (cleanPath.endsWith("/")) {
            cleanPath = cleanPath.substring(0, cleanPath.length() - 1);
        }
        return cleanPath;
    }

    private String buildAuthority(String scheme, String host, int port) {
        if (port == -1 || ("https".equals(scheme) && port == 443) || ("http".equals(scheme) && port == 80)) {
            return host;
        }
        return host + ":" + port;
    }

    /**
     * 校验并规范化后的 GitHub 兼容仓库标识信息。
     */
    public record ParsedGitHubRepo(
            String owner,
            String repo,
            String repoKey,
            String canonicalUrl,
            String cloneUrl,
            String host,
            String apiBaseUrl
    ) {
        /**
         * 兼容旧版 5 参构造器（默认归属 {@code github.com}）。
         */
        public ParsedGitHubRepo(String owner, String repo, String repoKey, String canonicalUrl, String cloneUrl) {
            this(owner, repo, repoKey, canonicalUrl, cloneUrl, "github.com", "https://api.github.com");
        }
    }

    /**
     * 校验并规范化后的 GitHub 兼容 Pull Request 标识信息。
     */
    public record ParsedGitHubPr(
            String owner,
            String repo,
            String repoKey,
            int prNumber,
            String canonicalPrUrl,
            String canonicalRepoUrl,
            String host,
            String apiBaseUrl
    ) {
        /**
         * 兼容旧版 6 参构造器（默认归属 {@code github.com}）。
         */
        public ParsedGitHubPr(String owner, String repo, String repoKey, int prNumber,
                              String canonicalPrUrl, String canonicalRepoUrl) {
            this(owner, repo, repoKey, prNumber, canonicalPrUrl, canonicalRepoUrl, "github.com", "https://api.github.com");
        }
    }
}

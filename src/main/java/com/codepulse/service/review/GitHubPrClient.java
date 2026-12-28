package com.codepulse.service.review;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.exception.BusinessException;
import com.codepulse.service.git.GitHubUrlValidator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;

/**
 * GitHub Pull Request REST API 客户端。
 * <p>
 * 全程在数据库事务外调用受控配置的 {@code codepulse.github.api-base-url}，
 * 拉取 PR 元信息与全量变更文件 Unified Diff 补丁，并自动携带可选 {@code GITHUB_TOKEN} 与服务端出口代理。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GitHubPrClient {

    private static final int PER_PAGE = 100;
    private static final int MAX_REVIEW_FILES = 60;
    private static final int MAX_PAGES = 3;

    private final CodePulseProperties properties;
    private final OkHttpClient okHttpClient;
    private final ObjectMapper objectMapper;

    /**
     * 拉取远程 GitHub Pull Request 的完整元信息及变更文件列表（含 Unified Diff Patch）。
     *
     * @param parsedPr 经 {@link GitHubUrlValidator#validateAndParsePrUrl(String)} 白名单校验后的 PR 坐标
     * @return PR 元信息与变更文件集合
     */
    public GitHubPrData fetchPullRequest(GitHubUrlValidator.ParsedGitHubPr parsedPr) {
        OkHttpClient client = resolveHttpClient();
        String apiBase = resolveApiBaseUrl(parsedPr.apiBaseUrl());

        // 1. 拉取 PR 元信息
        String prEndpoint = apiBase + "/repos/" + parsedPr.owner() + "/" + parsedPr.repo() + "/pulls/" + parsedPr.prNumber();
        JsonNode prMeta = executeGetJson(client, prEndpoint, "拉取 GitHub PR 元信息失败");

        String title = prMeta.path("title").asText("");
        String body = prMeta.path("body").isNull() ? "" : prMeta.path("body").asText("");
        String state = prMeta.path("state").asText("open");
        String author = prMeta.path("user").path("login").asText("");
        String baseBranch = prMeta.path("base").path("ref").asText("");
        String headBranch = prMeta.path("head").path("ref").asText("");
        String baseSha = prMeta.path("base").path("sha").asText("");
        String headSha = prMeta.path("head").path("sha").asText("");
        int additions = prMeta.path("additions").asInt(0);
        int deletions = prMeta.path("deletions").asInt(0);
        int changedFilesCount = prMeta.path("changed_files").asInt(0);

        // 2. 分页拉取 PR 变更文件及 Unified Diff patch（受 MAX_REVIEW_FILES 上限保护）
        List<GitHubPrFile> files = new ArrayList<>();
        boolean truncated = false;
        for (int page = 1; page <= MAX_PAGES; page++) {
            String filesEndpoint = prEndpoint + "/files?per_page=" + PER_PAGE + "&page=" + page;
            JsonNode array = executeGetJson(client, filesEndpoint, "拉取 GitHub PR 变更文件列表失败");
            if (!array.isArray() || array.isEmpty()) {
                break;
            }
            for (JsonNode item : array) {
                if (files.size() >= MAX_REVIEW_FILES) {
                    truncated = true;
                    break;
                }
                files.add(new GitHubPrFile(
                        item.path("filename").asText(""),
                        item.path("previous_filename").isNull() ? null : item.path("previous_filename").asText(null),
                        item.path("status").asText("modified"),
                        item.path("additions").asInt(0),
                        item.path("deletions").asInt(0),
                        item.path("changes").asInt(0),
                        item.path("patch").isNull() ? "" : item.path("patch").asText("")
                ));
            }
            if (truncated || array.size() < PER_PAGE) {
                break;
            }
        }

        if (changedFilesCount <= 0) {
            changedFilesCount = files.size();
        }
        log.info("已拉取 GitHub PR: repoKey={}, pr=#{}, files={}, truncated={}, +{}/-{}",
                parsedPr.repoKey(), parsedPr.prNumber(), files.size(), truncated, additions, deletions);

        return new GitHubPrData(
                parsedPr.owner(),
                parsedPr.repo(),
                parsedPr.repoKey(),
                parsedPr.prNumber(),
                parsedPr.canonicalPrUrl(),
                title,
                body,
                state,
                author,
                baseBranch,
                headBranch,
                baseSha,
                headSha,
                additions,
                deletions,
                changedFilesCount,
                truncated,
                List.copyOf(files)
        );
    }

    private JsonNode executeGetJson(OkHttpClient client, String url, String errPrefix) {
        Request.Builder builder = new Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .header("User-Agent", "CodePulse-PR-Reviewer")
                .get();

        String token = properties.getGithub().getToken();
        if (token != null && !token.isBlank()) {
            builder.header("Authorization", "Bearer " + token.trim());
        }

        try (Response resp = client.newCall(builder.build()).execute()) {
            String respBody = resp.body() != null ? resp.body().string() : "";
            if (resp.isSuccessful()) {
                return objectMapper.readTree(respBody);
            }
            if (resp.code() == 404) {
                throw new BusinessException(404, "未找到对应 GitHub PR（或该仓库为私有库，需在服务端配置 GITHUB_TOKEN）");
            }
            if (resp.code() == 401) {
                throw new BusinessException(503, "GitHub API 鉴权失败（HTTP 401），请检查 GITHUB_TOKEN 配置");
            }
            if (resp.code() == 403 && "0".equals(resp.header("X-RateLimit-Remaining"))) {
                throw new BusinessException(429, "GitHub API 访问限额已耗尽，请配置 GITHUB_TOKEN 将限额提升至 5000 次/小时");
            }
            if (resp.code() == 403) {
                throw new BusinessException(403, "无权访问该 GitHub PR（HTTP 403），请确认仓库可见性或 GITHUB_TOKEN 权限");
            }
            throw new BusinessException(502, errPrefix + ": HTTP " + resp.code() + " - " + truncate(respBody, 240));
        } catch (BusinessException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new BusinessException(502, errPrefix + ": " + ex.getMessage());
        }
    }

    private OkHttpClient resolveHttpClient() {
        String proxyUrl = properties.getGithub().getProxyUrl();
        if (proxyUrl == null || proxyUrl.isBlank()) {
            return okHttpClient;
        }
        try {
            URI uri = URI.create(proxyUrl.trim());
            if (uri.getHost() == null || uri.getPort() <= 0) {
                return okHttpClient;
            }
            Proxy proxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress(uri.getHost(), uri.getPort()));
            return okHttpClient.newBuilder().proxy(proxy).build();
        } catch (Exception ex) {
            log.warn("解析 GitHub 出口代理失败，将直连 GitHub API: proxyUrl={}, reason={}", proxyUrl, ex.getMessage());
            return okHttpClient;
        }
    }

    private String resolveApiBaseUrl(String overrideBaseUrl) {
        String configuredBase = properties.getGithub().getApiBaseUrl();
        String base;
        if (overrideBaseUrl != null
                && !overrideBaseUrl.isBlank()
                && !"https://api.github.com".equalsIgnoreCase(overrideBaseUrl.trim())) {
            base = overrideBaseUrl;
        } else {
            base = configuredBase;
        }
        if (base == null || base.isBlank()) {
            return "https://api.github.com";
        }
        String trimmed = base.trim();
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    private String truncate(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        return text.length() <= maxLen ? text : text.substring(0, maxLen);
    }

    /**
     * GitHub PR 单个变更文件载荷。
     */
    public record GitHubPrFile(
            String filename,
            String previousFilename,
            String status,
            int additions,
            int deletions,
            int changes,
            String patch
    ) {
    }

    /**
     * GitHub PR 完整拉取结果。
     */
    public record GitHubPrData(
            String owner,
            String repo,
            String repoKey,
            int prNumber,
            String prUrl,
            String title,
            String body,
            String state,
            String author,
            String baseBranch,
            String headBranch,
            String baseCommitSha,
            String headCommitSha,
            int additions,
            int deletions,
            int changedFileCount,
            boolean filesTruncated,
            List<GitHubPrFile> files
    ) {
    }
}

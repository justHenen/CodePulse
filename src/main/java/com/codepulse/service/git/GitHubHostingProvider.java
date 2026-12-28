package com.codepulse.service.git;

import com.codepulse.service.review.GitHubPrClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.nio.file.Path;

/**
 * GitHub（及管理员白名单授权的 GitHub Enterprise Server）代码托管平台默认实现。
 */
@Component
@RequiredArgsConstructor
public class GitHubHostingProvider implements CodeHostingProvider {

    public static final String PLATFORM_ID = "github";

    private final GitHubUrlValidator urlValidator;
    private final GitRepositoryService gitRepositoryService;
    private final GitHubPrClient gitHubPrClient;

    @Override
    public String platformId() {
        return PLATFORM_ID;
    }

    @Override
    public ParsedRepoRef parseAndValidateRepoUrl(String repoUrl) {
        GitHubUrlValidator.ParsedGitHubRepo parsed = urlValidator.validateAndParse(repoUrl);
        return new ParsedRepoRef(
                PLATFORM_ID,
                parsed.host(),
                parsed.apiBaseUrl(),
                parsed.owner(),
                parsed.repo(),
                parsed.repoKey(),
                parsed.canonicalUrl(),
                parsed.cloneUrl()
        );
    }

    @Override
    public ParsedPrRef parseAndValidatePrUrl(String prUrl) {
        GitHubUrlValidator.ParsedGitHubPr parsed = urlValidator.validateAndParsePrUrl(prUrl);
        return new ParsedPrRef(
                PLATFORM_ID,
                parsed.host(),
                parsed.apiBaseUrl(),
                parsed.owner(),
                parsed.repo(),
                parsed.repoKey(),
                parsed.prNumber(),
                parsed.canonicalPrUrl(),
                parsed.canonicalRepoUrl()
        );
    }

    @Override
    public String validateOptionalRef(String rawRef) {
        return urlValidator.validateOptionalRef(rawRef);
    }

    @Override
    public GitRepositoryService.RemoteHeadInfo resolveRemoteHead(ParsedRepoRef repo, String optionalRef) {
        return gitRepositoryService.resolveRemoteHead(repo.toGitHubRepo(), optionalRef);
    }

    @Override
    public GitRepositoryService.ClonedRepoResult shallowClone(ParsedRepoRef repo, String targetRef, String jobId) {
        return gitRepositoryService.shallowClone(repo.toGitHubRepo(), targetRef, jobId);
    }

    @Override
    public void cleanupCloneDir(Path localDir) {
        gitRepositoryService.cleanupCloneDir(localDir);
    }

    @Override
    public GitHubPrClient.GitHubPrData fetchPullRequest(ParsedPrRef pr) {
        return gitHubPrClient.fetchPullRequest(pr.toGitHubPr());
    }
}

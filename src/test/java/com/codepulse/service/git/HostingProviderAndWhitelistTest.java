package com.codepulse.service.git;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.exception.BusinessException;
import com.codepulse.service.review.GitHubPrClient;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * 可扩展代码托管平台抽象与管理员可配置防 SSRF 主机白名单单元测试。
 */
class HostingProviderAndWhitelistTest {

    @Test
    void shouldAllowAdminConfiguredPrivateGitHostWhileAlwaysBlockingCloudMetadataIp() throws Exception {
        CodePulseProperties props = new CodePulseProperties();
        CodePulseProperties.AllowedHostRule corpGhe = new CodePulseProperties.AllowedHostRule();
        corpGhe.setHost("git.corp.internal");
        corpGhe.setPlatform("github");
        corpGhe.setApiBaseUrl("https://git.corp.internal/api/v3");
        corpGhe.setAllowPrivateNetwork(true);
        corpGhe.setAllowHttp(false);

        CodePulseProperties.AllowedHostRule misconfiguredMetadata = new CodePulseProperties.AllowedHostRule();
        misconfiguredMetadata.setHost("169.254.169.254");
        misconfiguredMetadata.setPlatform("github");
        misconfiguredMetadata.setAllowPrivateNetwork(true);
        misconfiguredMetadata.setAllowHttp(true);

        props.getHosting().setAllowedHosts(List.of(corpGhe, misconfiguredMetadata));

        HostingHostWhitelistValidator validator = new HostingHostWhitelistValidator(props) {
            @Override
            protected InetAddress[] resolveAddresses(String host) {
                try {
                    if ("git.corp.internal".equals(host)) {
                        return new InetAddress[]{InetAddress.getByName("10.10.1.25")};
                    }
                    return new InetAddress[]{InetAddress.getByName("169.254.169.254")};
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            }
        };

        // 1. 管理员显式开启 allowPrivateNetwork 的内网域名合法放行
        CodePulseProperties.AllowedHostRule matched = validator.validateAndMatchHost(
                URI.create("https://git.corp.internal/team/service"));
        assertThat(matched.getApiBaseUrl()).isEqualTo("https://git.corp.internal/api/v3");

        // 2. 云元数据地址即便被误填进白名单也永远硬禁止
        assertThatThrownBy(() -> validator.validateAndMatchHost(URI.create("http://169.254.169.254/latest/meta-data")))
                .isInstanceOf(BusinessException.class)
                .extracting("code")
                .isEqualTo(400);

        // 3. 未在白名单登记的其它内网 IP 一律拒绝
        assertThatThrownBy(() -> validator.validateAndMatchHost(URI.create("https://10.10.1.26/team/service")))
                .isInstanceOf(BusinessException.class)
                .extracting("code")
                .isEqualTo(400);
    }

    @Test
    void shouldBlockDnsRebindingToPrivateIpWhenAllowPrivateNetworkIsFalse() {
        CodePulseProperties props = new CodePulseProperties();
        HostingHostWhitelistValidator validator = new HostingHostWhitelistValidator(props) {
            @Override
            protected InetAddress[] resolveAddresses(String host) {
                try {
                    return new InetAddress[]{InetAddress.getByName("192.168.1.10")};
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            }
        };

        assertThatThrownBy(() -> validator.validateAndMatchHost(URI.create("https://github.com/owner/repo")))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("未授权内网");
    }

    @Test
    void shouldRouteDynamicallyToPluggableHostingProviderWithoutModifyingCallers() {
        CodePulseProperties props = new CodePulseProperties();
        CodePulseProperties.AllowedHostRule gitlabRule = new CodePulseProperties.AllowedHostRule();
        gitlabRule.setHost("gitlab.example.org");
        gitlabRule.setPlatform("gitlab");
        gitlabRule.setApiBaseUrl("https://gitlab.example.org/api/v4");
        gitlabRule.setAllowPrivateNetwork(false);
        props.getHosting().setAllowedHosts(List.of(
                props.getHosting().getAllowedHosts().get(0),
                gitlabRule
        ));

        HostingHostWhitelistValidator whitelist = new HostingHostWhitelistValidator(props) {
            @Override
            protected InetAddress[] resolveAddresses(String host) {
                try {
                    return new InetAddress[]{InetAddress.getByName("93.184.216.34")};
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            }
        };

        GitHubHostingProvider githubProvider = new GitHubHostingProvider(
                new GitHubUrlValidator(whitelist), mock(GitRepositoryService.class), mock(GitHubPrClient.class));
        CodeHostingProvider stubGitLabProvider = new StubGitLabProvider();

        CodeHostingProviderRegistry registry = new CodeHostingProviderRegistry(
                whitelist, List.of(githubProvider, stubGitLabProvider));

        assertThat(registry.listRegisteredPlatforms()).containsExactly("github", "gitlab");

        CodeHostingProviderRegistry.ResolvedRepo gh = registry.resolveForRepoUrl("https://github.com/owner/app");
        assertThat(gh.provider().platformId()).isEqualTo("github");
        assertThat(gh.repo().repoKey()).isEqualTo("owner/app");

        CodeHostingProviderRegistry.ResolvedRepo gl = registry.resolveForRepoUrl("https://gitlab.example.org/group/core");
        assertThat(gl.provider().platformId()).isEqualTo("gitlab");
        assertThat(gl.repo().repoKey()).isEqualTo("group/core");
    }

    private static final class StubGitLabProvider implements CodeHostingProvider {
        @Override
        public String platformId() {
            return "gitlab";
        }

        @Override
        public ParsedRepoRef parseAndValidateRepoUrl(String repoUrl) {
            return new ParsedRepoRef("gitlab", "gitlab.example.org", "https://gitlab.example.org/api/v4",
                    "group", "core", "group/core", repoUrl, repoUrl + ".git");
        }

        @Override
        public ParsedPrRef parseAndValidatePrUrl(String prUrl) {
            return new ParsedPrRef("gitlab", "gitlab.example.org", "https://gitlab.example.org/api/v4",
                    "group", "core", "group/core", 1, prUrl, "https://gitlab.example.org/group/core");
        }

        @Override
        public String validateOptionalRef(String rawRef) {
            return rawRef == null ? "" : rawRef.trim();
        }

        @Override
        public GitRepositoryService.RemoteHeadInfo resolveRemoteHead(ParsedRepoRef repo, String optionalRef) {
            return new GitRepositoryService.RemoteHeadInfo("main", "sha1");
        }

        @Override
        public GitRepositoryService.ClonedRepoResult shallowClone(ParsedRepoRef repo, String targetRef, String jobId) {
            return new GitRepositoryService.ClonedRepoResult(Path.of("."), "main", "sha1");
        }

        @Override
        public void cleanupCloneDir(Path localDir) {
        }

        @Override
        public GitHubPrClient.GitHubPrData fetchPullRequest(ParsedPrRef pr) {
            return null;
        }
    }
}

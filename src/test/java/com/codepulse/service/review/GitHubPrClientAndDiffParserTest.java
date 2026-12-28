package com.codepulse.service.review;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.exception.BusinessException;
import com.codepulse.service.git.GitHubUrlValidator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M3 GitHub PR URL 防 SSRF 白名单、GitHub PR API 客户端与 Unified Diff 解析器单元测试。
 */
class GitHubPrClientAndDiffParserTest {

    private final GitHubUrlValidator urlValidator = GitHubUrlValidator.withDefaultWhitelist();
    private final UnifiedDiffParser diffParser = new UnifiedDiffParser();
    private final ObjectMapper objectMapper = new ObjectMapper();

    private HttpServer mockGitHub;
    private final AtomicReference<String> receivedAuth = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        mockGitHub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockGitHub.createContext("/repos/owner/demo/pulls/42", exchange -> {
            receivedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String path = exchange.getRequestURI().getPath();
            byte[] resp;
            if (path.endsWith("/files")) {
                resp = """
                        [
                          {
                            "filename": "src/main/java/com/demo/OrderService.java",
                            "status": "modified",
                            "additions": 4,
                            "deletions": 1,
                            "changes": 5,
                            "patch": "@@ -20,5 +20,8 @@ public class OrderService {\\n     public void createOrder(Long id) {\\n-        orderMapper.insert(id);\\n+        @Transactional\\n+        orderMapper.insert(id);\\n+        paymentClient.chargeRemote(id);\\n+        UserContextHolder.set(id);\\n     }"
                          },
                          {
                            "filename": "package-lock.json",
                            "status": "modified",
                            "additions": 100,
                            "deletions": 50,
                            "changes": 150,
                            "patch": "@@ -1,2 +1,2 @@\\n-old\\n+new"
                          }
                        ]
                        """.getBytes(StandardCharsets.UTF_8);
            } else {
                resp = """
                        {
                          "number": 42,
                          "title": "feat: add remote payment charge in order creation",
                          "body": "Adds remote payment call.",
                          "state": "open",
                          "user": { "login": "alice" },
                          "base": { "ref": "main", "sha": "base111222" },
                          "head": { "ref": "feat/pay", "sha": "head333444" },
                          "additions": 104,
                          "deletions": 51,
                          "changed_files": 2
                        }
                        """.getBytes(StandardCharsets.UTF_8);
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        mockGitHub.createContext("/repos/owner/demo/pulls/429", exchange -> {
            exchange.getResponseHeaders().add("X-RateLimit-Remaining", "0");
            byte[] resp = "{\"message\":\"API rate limit exceeded\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(403, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        mockGitHub.start();
    }

    @AfterEach
    void tearDown() {
        if (mockGitHub != null) {
            mockGitHub.stop(0);
        }
    }

    @Test
    void shouldValidateGitHubPrUrlsAndRejectSsrfPayloads() {
        GitHubUrlValidator.ParsedGitHubPr ok1 = urlValidator.validateAndParsePrUrl("https://github.com/Owner-1/CodePulse/pull/42");
        assertThat(ok1.repoKey()).isEqualTo("owner-1/codepulse");
        assertThat(ok1.prNumber()).isEqualTo(42);
        assertThat(ok1.canonicalPrUrl()).isEqualTo("https://github.com/Owner-1/CodePulse/pull/42");

        GitHubUrlValidator.ParsedGitHubPr ok2 = urlValidator.validateAndParsePrUrl("https://github.com/owner/demo/pull/9/files");
        assertThat(ok2.prNumber()).isEqualTo(9);

        List<String> invalidUrls = List.of(
                "",
                "http://github.com/owner/demo/pull/1",
                "https://127.0.0.1/owner/demo/pull/1",
                "https://169.254.169.254/latest/meta-data/pull/1",
                "https://github.com:8443/owner/demo/pull/1",
                "https://user:pass@github.com/owner/demo/pull/1",
                "https://github.com/owner/demo/issues/1",
                "https://github.com/owner/demo/pull/0",
                "https://github.com/owner/demo/pull/abc",
                "https://github.com/owner/../admin/pull/1",
                "https://github.com/owner/demo/pull/1?token=leak"
        );
        for (String bad : invalidUrls) {
            assertThatThrownBy(() -> urlValidator.validateAndParsePrUrl(bad))
                    .as("应当拦截非法 PR URL: %s", bad)
                    .isInstanceOf(BusinessException.class)
                    .extracting(ex -> ((BusinessException) ex).getCode())
                    .isEqualTo(400);
        }
    }

    @Test
    void shouldFetchPullRequestFilesAndParseUnifiedDiffAccurately() {
        CodePulseProperties props = new CodePulseProperties();
        props.getGithub().setApiBaseUrl("http://127.0.0.1:" + mockGitHub.getAddress().getPort());
        props.getGithub().setToken("ghp_test_token");

        GitHubPrClient client = new GitHubPrClient(props, new OkHttpClient(), objectMapper);
        GitHubUrlValidator.ParsedGitHubPr parsedPr = urlValidator.validateAndParsePrUrl("https://github.com/owner/demo/pull/42");

        GitHubPrClient.GitHubPrData prData = client.fetchPullRequest(parsedPr);

        assertThat(receivedAuth.get()).isEqualTo("Bearer ghp_test_token");
        assertThat(prData.title()).isEqualTo("feat: add remote payment charge in order creation");
        assertThat(prData.author()).isEqualTo("alice");
        assertThat(prData.baseBranch()).isEqualTo("main");
        assertThat(prData.headBranch()).isEqualTo("feat/pay");
        assertThat(prData.files()).hasSize(2);

        List<UnifiedDiffParser.ParsedDiffFile> diffFiles = diffParser.parseFiles(prData.files());
        assertThat(diffFiles).hasSize(2);

        UnifiedDiffParser.ParsedDiffFile javaDiff = diffFiles.get(0);
        assertThat(javaDiff.skipped()).isFalse();
        assertThat(javaDiff.language()).isEqualTo("java");
        assertThat(javaDiff.hunks()).hasSize(1);
        assertThat(javaDiff.newChangedRanges()).containsExactly(new UnifiedDiffParser.LineRange(21, 24));
        assertThat(javaDiff.oldChangedRanges()).containsExactly(new UnifiedDiffParser.LineRange(21, 21));
        assertThat(javaDiff.addedReferencedSymbols()).contains("@Transactional", "insert", "chargeRemote", "set");

        // lock 噪声文件应被自动标记跳过
        assertThat(diffFiles.get(1).skipped()).isTrue();

        // 验证 GitHub API 403 RateLimit 映射为 429
        GitHubUrlValidator.ParsedGitHubPr rateLimitedPr = urlValidator.validateAndParsePrUrl("https://github.com/owner/demo/pull/429");
        assertThatThrownBy(() -> client.fetchPullRequest(rateLimitedPr))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(429);
    }
}

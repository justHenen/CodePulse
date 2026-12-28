package com.codepulse.service.git;

import com.codepulse.exception.BusinessException;
import com.codepulse.util.PathSafetyUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * GitHub URL 白名单防 SSRF 校验器与路径穿越防护工具单元测试。
 */
class GitHubUrlValidatorAndPathSafetyTest {

    private final GitHubUrlValidator validator = GitHubUrlValidator.withDefaultWhitelist();

    @Test
    void shouldAcceptAndNormalizeValidGitHubUrls() {
        GitHubUrlValidator.ParsedGitHubRepo r1 = validator.validateAndParse("https://github.com/Spring-Projects/Spring-Petclinic");
        assertThat(r1.owner()).isEqualTo("Spring-Projects");
        assertThat(r1.repo()).isEqualTo("Spring-Petclinic");
        assertThat(r1.repoKey()).isEqualTo("spring-projects/spring-petclinic");
        assertThat(r1.canonicalUrl()).isEqualTo("https://github.com/Spring-Projects/Spring-Petclinic");
        assertThat(r1.cloneUrl()).isEqualTo("https://github.com/Spring-Projects/Spring-Petclinic.git");

        GitHubUrlValidator.ParsedGitHubRepo r2 = validator.validateAndParse("https://github.com/apache/rocketmq.git");
        assertThat(r2.repoKey()).isEqualTo("apache/rocketmq");
        assertThat(r2.canonicalUrl()).isEqualTo("https://github.com/apache/rocketmq");

        GitHubUrlValidator.ParsedGitHubRepo r3 = validator.validateAndParse("https://github.com/owner/repo.name_1/");
        assertThat(r3.repoKey()).isEqualTo("owner/repo.name_1");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "http://github.com/owner/repo",
            "file:///etc/passwd",
            "ssh://git@github.com/owner/repo.git",
            "git://github.com/owner/repo.git",
            "https://127.0.0.1/owner/repo",
            "https://localhost/owner/repo",
            "https://169.254.169.254/latest/meta-data",
            "https://github.com.evil.com/owner/repo",
            "https://evil.com/github.com/owner/repo",
            "https://user:pass@github.com/owner/repo",
            "https://github.com:8443/owner/repo",
            "https://github.com/owner/repo?tab=readme",
            "https://github.com/owner/repo#readme",
            "https://github.com/owner/repo/tree/main",
            "https://github.com/owner/..",
            "https://github.com/owner/%2e%2e",
            "https://github.com/owner/repo;whoami",
            "https://github.com/owner/repo|cat",
            "https://github.com/-badowner/repo"
    })
    void shouldRejectUnsafeOrNonGitHubUrls(String badUrl) {
        assertThatThrownBy(() -> validator.validateAndParse(badUrl))
                .isInstanceOf(BusinessException.class)
                .extracting("code")
                .isEqualTo(400);
    }

    @Test
    void shouldValidateOptionalGitRefStrictly() {
        assertThat(validator.validateOptionalRef(null)).isEmpty();
        assertThat(validator.validateOptionalRef("   ")).isEmpty();
        assertThat(validator.validateOptionalRef("main")).isEqualTo("main");
        assertThat(validator.validateOptionalRef("feature/m1-ast_1.0")).isEqualTo("feature/m1-ast_1.0");

        for (String badRef : new String[]{"-u", "--upload-pack=sh", "../main", "a..b", "refs//main", "main.lock", "a@{1}"}) {
            assertThatThrownBy(() -> validator.validateOptionalRef(badRef))
                    .isInstanceOf(BusinessException.class);
        }
    }

    @Test
    void shouldBlockPathTraversalInWorkspaceAndRepoRoot(@TempDir Path tempDir) throws Exception {
        Path repoRoot = Files.createDirectories(tempDir.resolve("repo"));
        Path outsideFile = Files.writeString(tempDir.resolve("secret.txt"), "top-secret");
        Path insideFile = Files.writeString(repoRoot.resolve("App.java"), "class App {}");

        Path safeChild = PathSafetyUtils.resolveSafeChild(tempDir, "repo/sub");
        assertThat(safeChild).isEqualTo(tempDir.toAbsolutePath().normalize().resolve("repo/sub"));

        assertThatThrownBy(() -> PathSafetyUtils.resolveSafeChild(repoRoot, "../secret.txt"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> PathSafetyUtils.resolveSafeChild(repoRoot, "/etc/passwd"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> PathSafetyUtils.resolveSafeChild(repoRoot, "C:\\Windows\\win.ini"))
                .isInstanceOf(BusinessException.class);

        assertThat(PathSafetyUtils.isSafeRegularFileInsideRoot(repoRoot, insideFile)).isTrue();
        assertThat(PathSafetyUtils.isSafeRegularFileInsideRoot(repoRoot, outsideFile)).isFalse();
        assertThat(PathSafetyUtils.toPosixRelativePath(repoRoot, insideFile)).isEqualTo("App.java");
    }
}

package com.codepulse.service.qa;

import com.codepulse.dto.SourceSnippetVO;
import com.codepulse.entity.CodeSymbol;
import com.codepulse.entity.RepoProject;
import com.codepulse.exception.BusinessException;
import com.codepulse.mapper.CodeSymbolMapper;
import com.codepulse.mapper.RepoProjectMapper;
import com.codepulse.util.PathSafetyUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

/**
 * 受控源码片段查看与路径穿越防护单元测试。
 */
@ExtendWith(MockitoExtension.class)
class SourceSnippetServiceTest {

    @Mock
    private RepoProjectMapper repoProjectMapper;

    @Mock
    private CodeSymbolMapper codeSymbolMapper;

    @Test
    void shouldRejectPathTraversalAndIllegalPaths() {
        assertThat(PathSafetyUtils.normalizeSafeRepoRelativePath("src/main/java/App.java"))
                .isEqualTo("src/main/java/App.java");

        List<String> maliciousPaths = List.of(
                "",
                "   ",
                "../secret.txt",
                "src/../../etc/passwd",
                "/etc/passwd",
                "C:/Windows/System32/drivers/etc/hosts",
                "src\\main\\App.java",
                "file:///etc/passwd",
                "src/./App.java",
                "src//App.java",
                "src/App.java\0.txt"
        );

        for (String bad : maliciousPaths) {
            assertThatThrownBy(() -> PathSafetyUtils.normalizeSafeRepoRelativePath(bad))
                    .as("应当拒绝非法路径: %s", bad)
                    .isInstanceOf(BusinessException.class)
                    .extracting(ex -> ((BusinessException) ex).getCode())
                    .isEqualTo(400);
        }
    }

    @Test
    void shouldLoadHighlightedSnippetFromSymbolTableAndRejectUnindexedFile() {
        SourceSnippetService service = new SourceSnippetService(repoProjectMapper, codeSymbolMapper);

        when(repoProjectMapper.selectById(1L)).thenReturn(RepoProject.builder()
                .id(1L)
                .repoKey("owner/demo")
                .activeCommitSha("sha111")
                .build());

        when(codeSymbolMapper.selectByRepoCommitAndFilePath(1L, "sha111", "src/App.java"))
                .thenReturn(List.of(CodeSymbol.builder()
                        .filePath("src/App.java")
                        .language("java")
                        .startLine(10)
                        .endLine(12)
                        .content("public void a() {\n  run();\n}")
                        .build()));

        SourceSnippetVO snippet = service.getSourceSnippet(1L, "src/App.java", null, 11, 11, 5);
        assertThat(snippet.getSourceOrigin()).isEqualTo("SYMBOL_TABLE");
        assertThat(snippet.getLines()).hasSize(3);
        assertThat(snippet.getLines().get(0).isHighlighted()).isFalse();
        assertThat(snippet.getLines().get(1).getLineNumber()).isEqualTo(11);
        assertThat(snippet.getLines().get(1).isHighlighted()).isTrue();
        assertThat(snippet.getLines().get(2).isHighlighted()).isFalse();

        when(codeSymbolMapper.selectByRepoCommitAndFilePath(1L, "sha111", ".env"))
                .thenReturn(List.of());
        assertThatThrownBy(() -> service.getSourceSnippet(1L, ".env", null, 1, 5, 10))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(404);
    }
}

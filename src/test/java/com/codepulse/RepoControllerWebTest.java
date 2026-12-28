package com.codepulse;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.controller.IndexJobController;
import com.codepulse.controller.RepoController;
import com.codepulse.dto.CodeSymbolVO;
import com.codepulse.dto.IndexJobVO;
import com.codepulse.dto.RepoProjectVO;
import com.codepulse.dto.SourceLineVO;
import com.codepulse.dto.SourceSnippetVO;
import com.codepulse.dto.SubmitRepoIndexResponse;
import com.codepulse.dto.SymbolPageVO;
import com.codepulse.enums.IndexJobStage;
import com.codepulse.enums.RepoStatus;
import com.codepulse.exception.GlobalExceptionHandler;
import com.codepulse.service.index.RepoIndexAppService;
import com.codepulse.service.qa.SourceSnippetService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * M1 仓库与任务 REST 控制器切片测试（验证参数校验、符号隔离接口、受控源码高亮与 SSE 端点）。
 */
@WebMvcTest({RepoController.class, IndexJobController.class})
@Import({
        CodePulseProperties.class,
        GlobalExceptionHandler.class
})
@TestPropertySource(properties = {
        "codepulse.name=CodePulse",
        "codepulse.version=0.1.0-M1"
})
class RepoControllerWebTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private RepoIndexAppService repoIndexAppService;

    @MockitoBean
    private SourceSnippetService sourceSnippetService;

    @Test
    void shouldValidateBlankRepoUrlAndSubmitValidIndexRequest() throws Exception {
        mockMvc.perform(post("/api/repos/index")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repoUrl\":\"\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400));

        when(repoIndexAppService.submitIndexJob(any())).thenReturn(SubmitRepoIndexResponse.builder()
                .repoId(1L)
                .repoKey("spring-projects/spring-petclinic")
                .repoUrl("https://github.com/spring-projects/spring-petclinic")
                .branch("main")
                .commitSha("abc1234567890")
                .jobId("job-a1b2c3d4")
                .stage(IndexJobStage.QUEUED.name())
                .progress(5)
                .alreadyIndexed(false)
                .message("已入队")
                .build());

        mockMvc.perform(post("/api/repos/index")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repoUrl\":\"https://github.com/spring-projects/spring-petclinic\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.jobId").value("job-a1b2c3d4"))
                .andExpect(jsonPath("$.data.commitSha").value("abc1234567890"));
    }

    @Test
    void shouldReturnReposSymbolsAndJobSseStream() throws Exception {
        when(repoIndexAppService.listRepos()).thenReturn(List.of(RepoProjectVO.builder()
                .id(1L)
                .repoKey("owner/demo")
                .status(RepoStatus.READY.name())
                .activeCommitSha("sha999")
                .indexedFileCount(12)
                .indexedChunkCount(48)
                .build()));

        mockMvc.perform(get("/api/repos"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].repoKey").value("owner/demo"))
                .andExpect(jsonPath("$.data[0].indexedChunkCount").value(48));

        when(repoIndexAppService.queryRepoSymbols(eq(1L), eq(null), eq("java"), eq("METHOD"), eq("create"), eq(1), eq(20)))
                .thenReturn(SymbolPageVO.builder()
                        .repoId(1L)
                        .repoKey("owner/demo")
                        .commitSha("sha999")
                        .total(1)
                        .page(1)
                        .size(20)
                        .languageStats(Map.of("java", 1L))
                        .items(List.of(CodeSymbolVO.builder()
                                .id(100L)
                                .filePath("src/main/java/OrderService.java")
                                .language("java")
                                .symbolType("METHOD")
                                .symbolName("createOrder")
                                .startLine(12)
                                .endLine(40)
                                .annotations(List.of("@Transactional"))
                                .calledSymbols(List.of("orderMapper.insert"))
                                .build()))
                        .build());

        mockMvc.perform(get("/api/repos/1/symbols")
                        .param("language", "java")
                        .param("symbolType", "METHOD")
                        .param("keyword", "create"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.commitSha").value("sha999"))
                .andExpect(jsonPath("$.data.items[0].symbolName").value("createOrder"))
                .andExpect(jsonPath("$.data.items[0].startLine").value(12));

        when(repoIndexAppService.getJob("job-1")).thenReturn(IndexJobVO.builder()
                .jobId("job-1")
                .stage(IndexJobStage.EMBEDDING.name())
                .progress(72)
                .build());

        mockMvc.perform(get("/api/jobs/job-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stage").value("EMBEDDING"))
                .andExpect(jsonPath("$.data.progress").value(72));

        SseEmitter emitter = new SseEmitter(1000L);
        emitter.complete();
        when(repoIndexAppService.subscribeJobEvents("job-1")).thenReturn(emitter);

        mockMvc.perform(get("/api/jobs/job-1/events")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted());

        when(sourceSnippetService.getSourceSnippet(eq(1L), eq("src/main/java/OrderService.java"), eq(null), eq(12), eq(14), eq(20)))
                .thenReturn(SourceSnippetVO.builder()
                        .repoId(1L)
                        .repoKey("owner/demo")
                        .commitSha("sha999")
                        .filePath("src/main/java/OrderService.java")
                        .language("java")
                        .totalLines(40)
                        .windowStartLine(1)
                        .windowEndLine(34)
                        .highlightStartLine(12)
                        .highlightEndLine(14)
                        .sourceOrigin("MINIO_SNAPSHOT")
                        .lines(List.of(
                                SourceLineVO.builder().lineNumber(12).content("@Transactional").highlighted(true).build(),
                                SourceLineVO.builder().lineNumber(13).content("public void createOrder() {").highlighted(true).build()
                        ))
                        .build());

        mockMvc.perform(get("/api/repos/1/source")
                        .param("filePath", "src/main/java/OrderService.java")
                        .param("startLine", "12")
                        .param("endLine", "14"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.sourceOrigin").value("MINIO_SNAPSHOT"))
                .andExpect(jsonPath("$.data.lines[0].highlighted").value(true));
    }
}

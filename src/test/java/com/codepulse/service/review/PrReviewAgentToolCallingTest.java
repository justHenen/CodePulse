package com.codepulse.service.review;

import com.codepulse.dto.SourceLineVO;
import com.codepulse.dto.SourceSnippetVO;
import com.codepulse.entity.CodeSymbol;
import com.codepulse.mapper.CodeSymbolMapper;
import com.codepulse.service.qa.LlmChatService;
import com.codepulse.service.qa.SourceSnippetService;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PR 审查 LangChain4j 多步 Tool Calling Agent 编排与安全隔离工具执行单元测试。
 */
@ExtendWith(MockitoExtension.class)
class PrReviewAgentToolCallingTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final UnifiedDiffParser diffParser = new UnifiedDiffParser();

    @Mock
    private LlmChatService llmChatService;

    @Mock
    private CodeSymbolMapper codeSymbolMapper;

    @Mock
    private SourceSnippetService sourceSnippetService;

    @Test
    void shouldExecuteMultiStepToolCallingLoopAndIdentifyCrossFileDefect() {
        PrReviewToolExecutor toolExecutor = new PrReviewToolExecutor(codeSymbolMapper, sourceSnippetService, objectMapper);
        PrReviewEngine engine = new PrReviewEngine(llmChatService, objectMapper);

        GitHubPrClient.GitHubPrFile file = new GitHubPrClient.GitHubPrFile(
                "src/main/java/com/demo/pay/PaymentOrderService.java",
                null, "modified", 4, 0, 4,
                """
                @@ -32,4 +32,8 @@ public class PaymentOrderService {
                     @Transactional(rollbackFor = Exception.class)
                     public void payOrder(Long orderId) {
                +        paymentProcessor.settleOrder(orderId);
                     }
                 }
                """
        );
        GitHubPrClient.GitHubPrData prData = new GitHubPrClient.GitHubPrData(
                "owner", "pay", "owner/pay", 42, "https://github.com/owner/pay/pull/42",
                "feat: settle order", "", "open", "dev", "main", "feat/pay",
                "base", "head", 4, 0, 1, false, List.of(file)
        );
        List<UnifiedDiffParser.ParsedDiffFile> diffFiles = diffParser.parseFiles(List.of(file));

        CodeSymbol callee = CodeSymbol.builder()
                .pointId("pt-callee-1")
                .repoId(1L)
                .commitSha("sha-1")
                .filePath("src/main/java/com/demo/pay/PaymentProcessor.java")
                .language("java")
                .symbolType("METHOD")
                .symbolName("settleOrder")
                .qualifiedName("com.demo.pay.PaymentProcessor#settleOrder")
                .signature("public void settleOrder(Long orderId)")
                .startLine(15)
                .endLine(30)
                .content("okHttpClient.newCall(req).execute();")
                .build();
        when(codeSymbolMapper.selectCalleeSymbols(eq(1L), eq("sha-1"), eq(List.of("settleOrder")), anyInt()))
                .thenReturn(List.of(callee));

        // Round 1: 模型自主决策调用 lookup_method_callees 反查下游实现
        ToolExecutionRequest toolReq = ToolExecutionRequest.builder()
                .id("call_1")
                .name(PrReviewToolExecutor.TOOL_LOOKUP_CALLEES)
                .arguments("{\"symbolName\":\"settleOrder\"}")
                .build();
        AiMessage step1 = AiMessage.from(toolReq);

        // Round 2: 模型拿到下游阻塞 HTTP IO 证据后，输出结构化 P0 缺陷 JSON
        String finalJson = """
                {
                  "summary": "发现长事务内嵌套同步阻塞 HTTP IO 的 P0 缺陷",
                  "findings": [
                    {
                      "severity": "P0",
                      "dimension": "CONCURRENCY_TRANSACTION",
                      "title": "@Transactional 长事务内调用外部 HTTP 支付接口拖垮连接池",
                      "filePath": "src/main/java/com/demo/pay/PaymentOrderService.java",
                      "startLine": 32,
                      "endLine": 36,
                      "evidence": "通过 lookup_method_callees 查得 settleOrder 内部使用 OkHttp 同步执行远程调用",
                      "suggestion": "改用 TransactionTemplate 短事务并将 HTTP 调用移出事务边界"
                    }
                  ]
                }
                """;
        AiMessage step2 = AiMessage.from(finalJson);
        when(llmChatService.chatWithTools(anyList(), anyList())).thenReturn(step1, step2);

        PrReviewToolExecutor.AgentToolSession session = toolExecutor.openRepositorySession(1L, "sha-1");
        PrContextEnricher.EnrichedPrContext seedContext = new PrContextEnricher.EnrichedPrContext(
                "CONTEXT_ENHANCED", 1L, "sha-1", List.of());

        PrReviewEngine.ReviewEngineResult result = engine.reviewWithAgent(
                prData, diffFiles, seedContext, toolExecutor, session);

        assertThat(result.agentSteps()).isEqualTo(2);
        assertThat(result.agentToolTrace()).hasSize(1);
        assertThat(result.agentToolTrace().get(0)).contains("lookup_method_callees");
        assertThat(result.p0Count()).isEqualTo(1);
        assertThat(result.riskLevel()).isEqualTo("HIGH");
        assertThat(session.getDiscoveredContexts()).hasSize(1);
        assertThat(session.getDiscoveredContexts().get(0).symbolName()).isEqualTo("settleOrder");
    }

    @Test
    void shouldSupportReadCodeLinesToolAndGracefullyFallbackOnToolCallingError() {
        PrReviewToolExecutor toolExecutor = new PrReviewToolExecutor(codeSymbolMapper, sourceSnippetService, objectMapper);
        PrReviewToolExecutor.AgentToolSession session = toolExecutor.openRepositorySession(2L, "sha-2");

        when(sourceSnippetService.getSourceSnippet(eq(2L), eq("src/App.java"), eq("sha-2"), eq(10), eq(20), anyInt()))
                .thenReturn(SourceSnippetVO.builder()
                        .filePath("src/App.java")
                        .windowStartLine(10)
                        .windowEndLine(11)
                        .lines(List.of(
                                SourceLineVO.builder().lineNumber(10).content("public void run() {").build(),
                                SourceLineVO.builder().lineNumber(11).content("}").build()
                        ))
                        .build());

        String output = toolExecutor.execute(ToolExecutionRequest.builder()
                .id("call_read")
                .name(PrReviewToolExecutor.TOOL_READ_CODE_LINES)
                .arguments("{\"filePath\":\"src/App.java\",\"startLine\":10,\"endLine\":20}")
                .build(), session);

        assertThat(output).contains("<UNTRUSTED_TOOL_OUTPUT").contains("L10: public void run() {");

        // 若上游模型不支持 Function Calling 抛异常，验证平滑降级为单步评审
        PrReviewEngine engine = new PrReviewEngine(llmChatService, objectMapper);
        when(llmChatService.chatWithTools(anyList(), anyList())).thenThrow(new RuntimeException("tool_calls unsupported"));
        when(llmChatService.generateAnswer(anyString(), anyString()))
                .thenReturn("{\"summary\":\"降级评审完成\",\"findings\":[]}");

        GitHubPrClient.GitHubPrFile file = new GitHubPrClient.GitHubPrFile(
                "src/App.java", null, "modified", 1, 0, 1, "@@ -1,1 +1,2 @@\n+int x = 1;");
        GitHubPrClient.GitHubPrData prData = new GitHubPrClient.GitHubPrData(
                "o", "r", "o/r", 1, "https://github.com/o/r/pull/1", "t", "", "open", "a",
                "main", "f", "b", "h", 1, 0, 1, false, List.of(file));

        PrReviewEngine.ReviewEngineResult fallback = engine.reviewWithAgent(
                prData, diffParser.parseFiles(List.of(file)),
                new PrContextEnricher.EnrichedPrContext("CONTEXT_ENHANCED", 2L, "sha-2", List.of()),
                toolExecutor, session);

        assertThat(fallback.riskLevel()).isEqualTo("CLEAN");
        verify(llmChatService).generateAnswer(anyString(), anyString());
    }

    @Test
    void shouldServeAddedPrFileFromDiffWithoutQueryingBaseSnapshot() {
        PrReviewToolExecutor toolExecutor = new PrReviewToolExecutor(codeSymbolMapper, sourceSnippetService, objectMapper);
        GitHubPrClient.GitHubPrFile addedFile = new GitHubPrClient.GitHubPrFile(
                "src/main/java/com/hmdp/exception/ErrorCode.java",
                null, "added", 4, 0, 4,
                """
                @@ -0,0 +1,4 @@
                +package com.hmdp.exception;
                +public enum ErrorCode {
                +    BAD_REQUEST(400)
                +}
                """
        );
        List<UnifiedDiffParser.ParsedDiffFile> diffFiles = diffParser.parseFiles(List.of(addedFile));
        PrReviewToolExecutor.AgentToolSession session = toolExecutor.openRepositorySession(3L, "base-sha", diffFiles);

        String output = toolExecutor.execute(ToolExecutionRequest.builder()
                .id("call_added")
                .name(PrReviewToolExecutor.TOOL_READ_CODE_LINES)
                .arguments("{\"filePath\":\"src/main/java/com/hmdp/exception/ErrorCode.java\",\"startLine\":1,\"endLine\":20}")
                .build(), session);

        assertThat(output)
                .contains("source=\"PR_DIFF_ADDED\"")
                .contains("L1: package com.hmdp.exception;")
                .contains("L3:     BAD_REQUEST(400)");
        verify(sourceSnippetService, never()).getSourceSnippet(anyLong(), anyString(), anyString(), anyInt(), anyInt(), anyInt());
    }
}

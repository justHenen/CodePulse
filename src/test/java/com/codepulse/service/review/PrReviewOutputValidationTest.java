package com.codepulse.service.review;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.codepulse.dto.IndexJobEvent;
import com.codepulse.entity.PrReviewRecord;
import com.codepulse.entity.RepoProject;
import com.codepulse.enums.RepoStatus;
import com.codepulse.mapper.CodeSymbolMapper;
import com.codepulse.mapper.PrReviewRecordMapper;
import com.codepulse.mapper.RepoProjectMapper;
import com.codepulse.service.event.TaskEventService;
import com.codepulse.service.git.CodeHostingProviderRegistry;
import com.codepulse.service.git.GitHubHostingProvider;
import com.codepulse.service.git.GitHubUrlValidator;
import com.codepulse.service.git.GitRepositoryService;
import com.codepulse.service.git.HostingHostWhitelistValidator;
import com.codepulse.service.index.RepoIndexPipelineService;
import com.codepulse.service.qa.LlmChatService;
import com.codepulse.service.qa.SourceSnippetService;
import com.codepulse.service.queue.JobLeaseHeartbeatManager;
import com.codepulse.service.queue.JobQueueWakeupPublisher;
import com.codepulse.service.security.RateLimitAndQuotaService;
import com.codepulse.service.security.RedisMutexLock;
import com.codepulse.service.trace.PipelineTraceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PR 审查引擎输出解析重试、失败终态与 Diff 位置白名单校验单元测试。
 */
@ExtendWith(MockitoExtension.class)
class PrReviewOutputValidationTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final UnifiedDiffParser diffParser = new UnifiedDiffParser();
    private final PrReportMarkdownRenderer renderer = new PrReportMarkdownRenderer();

    @Mock
    private LlmChatService llmChatService;
    @Mock
    private CodeSymbolMapper codeSymbolMapper;
    @Mock
    private SourceSnippetService sourceSnippetService;
    @Mock
    private GitRepositoryService gitRepositoryService;
    @Mock
    private GitHubPrClient gitHubPrClient;
    @Mock
    private PrContextEnricher prContextEnricher;
    @Mock
    private PrReviewToolExecutor mockedToolExecutor;
    @Mock
    private PrReviewEngine mockedReviewEngine;
    @Mock
    private RepoIndexPipelineService repoIndexPipelineService;
    @Mock
    private JobQueueWakeupPublisher wakeupPublisher;
    @Mock
    private JobLeaseHeartbeatManager heartbeatManager;
    @Mock
    private JobLeaseHeartbeatManager.LeaseHandle leaseHandle;
    @Mock
    private TaskEventService taskEventService;
    @Mock
    private RedisMutexLock redisMutexLock;
    @Mock
    private RateLimitAndQuotaService rateLimitAndQuotaService;
    @Mock
    private RepoProjectMapper repoProjectMapper;
    @Mock
    private PrReviewRecordMapper prReviewRecordMapper;
    @Mock
    private PipelineTraceService pipelineTraceService;

    @BeforeAll
    static void initMyBatisLambdaCache() {
        MybatisConfiguration cfg = new MybatisConfiguration();
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(cfg, ""), RepoProject.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(cfg, ""), PrReviewRecord.class);
    }

    @Test
    void shouldRetryOnceAndSucceedInSingleStepReviewWhenFirstOutputIsInvalidJson() {
        PrReviewEngine engine = new PrReviewEngine(llmChatService, objectMapper);
        GitHubPrClient.GitHubPrFile file = new GitHubPrClient.GitHubPrFile(
                "src/main/java/com/demo/OrderService.java",
                null, "modified", 2, 0, 2,
                "@@ -20,2 +20,4 @@ public class OrderService {\n     public void createOrder(Long id) {\n+        paymentClient.charge(id);\n+        orderMapper.insert(id);\n     }"
        );
        GitHubPrClient.GitHubPrData prData = buildPrData(12, List.of(file));
        List<UnifiedDiffParser.ParsedDiffFile> diffFiles = diffParser.parseFiles(prData.files());
        PrContextEnricher.EnrichedPrContext ctx = new PrContextEnricher.EnrichedPrContext("DIFF_ONLY", null, "", List.of());

        String validRetryJson = """
                {
                  "summary": "发现 1 项长事务风险",
                  "findings": [
                    {
                      "severity": "P1",
                      "dimension": "CONCURRENCY_TRANSACTION",
                      "title": "事务内同步调用远程支付",
                      "filePath": "src/main/java/com/demo/OrderService.java",
                      "startLine": 21,
                      "endLine": 22,
                      "evidence": "createOrder 内直接调用远程支付客户端",
                      "suggestion": "将远程支付移出数据库事务"
                    }
                  ]
                }
                """;
        when(llmChatService.generateAnswer(anyString(), anyString()))
                .thenReturn("{非法 JSON 片段: 未闭合")
                .thenReturn(validRetryJson);

        PrReviewEngine.ReviewEngineResult result = engine.review(prData, diffFiles, ctx);

        ArgumentCaptor<String> promptCaptor = ArgumentCaptor.forClass(String.class);
        verify(llmChatService, times(2)).generateAnswer(anyString(), promptCaptor.capture());
        String retryPrompt = promptCaptor.getAllValues().get(1);
        assertThat(retryPrompt)
                .contains("JSON")
                .contains("{非法 JSON 片段: 未闭合");

        assertThat(result.riskLevel()).isEqualTo("MEDIUM");
        assertThat(result.p1Count()).isEqualTo(1);
        assertThat(result.findings()).hasSize(1);
        assertThat(result.findings().get(0).getTitle()).isEqualTo("事务内同步调用远程支付");
    }

    @Test
    void shouldRetryOnceAndSucceedInAgentReviewWhenFirstOutputIsInvalidJson() {
        PrReviewToolExecutor toolExecutor = new PrReviewToolExecutor(codeSymbolMapper, sourceSnippetService, objectMapper);
        PrReviewEngine engine = new PrReviewEngine(llmChatService, objectMapper);

        GitHubPrClient.GitHubPrFile file = new GitHubPrClient.GitHubPrFile(
                "src/main/java/com/demo/OrderService.java",
                null, "modified", 1, 0, 1,
                "@@ -30,2 +30,3 @@\n     void pay() {\n+        remoteClient.call();\n     }"
        );
        GitHubPrClient.GitHubPrData prData = buildPrData(15, List.of(file));
        List<UnifiedDiffParser.ParsedDiffFile> diffFiles = diffParser.parseFiles(prData.files());
        PrReviewToolExecutor.AgentToolSession session = toolExecutor.openRepositorySession(1L, "sha-1");
        PrContextEnricher.EnrichedPrContext ctx = new PrContextEnricher.EnrichedPrContext("CONTEXT_ENHANCED", 1L, "sha-1", List.of());

        String validRetryJson = """
                {
                  "summary": "发现 1 项 P0 缺陷",
                  "findings": [
                    {
                      "severity": "P0",
                      "dimension": "SECURITY",
                      "title": "未校验远程回调目标地址",
                      "filePath": "src/main/java/com/demo/OrderService.java",
                      "startLine": 31,
                      "endLine": 31,
                      "evidence": "存在 SSRF 风险",
                      "suggestion": "增加域名白名单校验"
                    }
                  ]
                }
                """;
        when(llmChatService.chatWithTools(anyList(), anyList()))
                .thenReturn(AiMessage.from("这里是纯文本解释，忘记返回 JSON 了"))
                .thenReturn(AiMessage.from(validRetryJson));

        PrReviewEngine.ReviewEngineResult result = engine.reviewWithAgent(prData, diffFiles, ctx, toolExecutor, session);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ChatMessage>> conversationCaptor = ArgumentCaptor.forClass(List.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ToolSpecification>> toolsCaptor = ArgumentCaptor.forClass(List.class);
        verify(llmChatService, times(2)).chatWithTools(conversationCaptor.capture(), toolsCaptor.capture());
        verify(llmChatService, never()).generateAnswer(anyString(), anyString());

        // 第二次重试调用应禁用工具（空列表）并在会话末尾追加纠错 UserMessage
        assertThat(toolsCaptor.getAllValues().get(1)).isEmpty();
        List<ChatMessage> retryConversation = conversationCaptor.getAllValues().get(1);
        ChatMessage lastMessage = retryConversation.get(retryConversation.size() - 1);
        assertThat(lastMessage).isInstanceOf(UserMessage.class);
        assertThat(((UserMessage) lastMessage).singleText()).contains("JSON");

        assertThat(result.riskLevel()).isEqualTo("HIGH");
        assertThat(result.p0Count()).isEqualTo(1);
        assertThat(result.findings()).hasSize(1);
    }

    @Test
    void shouldThrowReviewOutputParseExceptionWhenFindingsMissingOrBothAttemptsInvalid() {
        PrReviewEngine engine = new PrReviewEngine(llmChatService, objectMapper);
        GitHubPrClient.GitHubPrFile file = new GitHubPrClient.GitHubPrFile(
                "src/App.java", null, "modified", 1, 0, 1, "@@ -1,1 +1,2 @@\n+int x = 1;"
        );
        GitHubPrClient.GitHubPrData prData = buildPrData(16, List.of(file));
        List<UnifiedDiffParser.ParsedDiffFile> diffFiles = diffParser.parseFiles(prData.files());
        PrContextEnricher.EnrichedPrContext ctx = new PrContextEnricher.EnrichedPrContext("DIFF_ONLY", null, "", List.of());

        // 首次缺少 findings，重试后 findings 仍非数组 -> 抛出 ReviewOutputParseException
        when(llmChatService.generateAnswer(anyString(), anyString()))
                .thenReturn("{\"summary\":\"缺少 findings 字段\"}")
                .thenReturn("{\"summary\":\"findings 类型错误\",\"findings\":\"none\"}");

        assertThatThrownBy(() -> engine.review(prData, diffFiles, ctx))
                .isInstanceOf(ReviewOutputParseException.class)
                .hasMessageContaining("findings");
        verify(llmChatService, times(2)).generateAnswer(anyString(), anyString());

        // 直接核对 parseReviewOutput 对空输出 / 无 JSON / 非法 JSON / 缺少 findings 的严格拒收
        assertThatThrownBy(() -> engine.parseReviewOutput("   "))
                .isInstanceOf(ReviewOutputParseException.class);
        assertThatThrownBy(() -> engine.parseReviewOutput("plain text without braces"))
                .isInstanceOf(ReviewOutputParseException.class);
        assertThatThrownBy(() -> engine.parseReviewOutput("{invalid json"))
                .isInstanceOf(ReviewOutputParseException.class);
        assertThatThrownBy(() -> engine.parseReviewOutput("{\"summary\":\"no findings\"}"))
                .isInstanceOf(ReviewOutputParseException.class);
        assertThatThrownBy(() -> engine.parseReviewOutput("{\"summary\":\"bad findings\",\"findings\":{}}"))
                .isInstanceOf(ReviewOutputParseException.class);
    }

    @Test
    void shouldMarkPrReviewFailedAndNotCompletedWhenEngineThrowsReviewOutputParseException() {
        PrReviewService service = createPrReviewService();
        String reviewId = "prrev-parse-fail-1";

        RepoProject readyRepo = RepoProject.builder()
                .id(10L)
                .repoKey("owner/demo")
                .activeCommitSha("base1")
                .status(RepoStatus.READY.name())
                .build();
        when(repoProjectMapper.selectById(10L)).thenReturn(readyRepo);
        when(prReviewRecordMapper.selectOne(any())).thenReturn(null);
        when(prReviewRecordMapper.updateStatusWithFence(eq(reviewId), eq(1L), anyString(), anyString())).thenReturn(1);
        when(prReviewRecordMapper.markFailedWithFence(eq(reviewId), eq(1L), anyString())).thenReturn(1);

        GitHubPrClient.GitHubPrFile file = new GitHubPrClient.GitHubPrFile(
                "src/App.java", null, "modified", 1, 0, 1, "@@ -1,1 +1,2 @@\n+int a = 1;"
        );
        GitHubPrClient.GitHubPrData prData = buildPrData(7, List.of(file));
        when(gitHubPrClient.fetchPullRequest(any())).thenReturn(prData);

        PrContextEnricher.EnrichedPrContext enriched = new PrContextEnricher.EnrichedPrContext(
                "CONTEXT_ENHANCED", 10L, "base1", List.of());
        when(prContextEnricher.enrich(eq(prData), any(), eq(readyRepo), eq("base1"))).thenReturn(enriched);

        PrReviewToolExecutor.AgentToolSession session = PrReviewToolExecutor.AgentToolSession.empty();
        when(mockedToolExecutor.openRepositorySession(eq(10L), eq("base1"), any())).thenReturn(session);
        when(mockedReviewEngine.reviewWithAgent(eq(prData), any(), eq(enriched), eq(mockedToolExecutor), eq(session)))
                .thenThrow(new ReviewOutputParseException("模型输出 JSON 缺少必需字段 findings 数组"));

        PrReviewRecord claimed = PrReviewRecord.builder()
                .reviewId(reviewId)
                .repoId(10L)
                .repoKey("owner/demo")
                .prNumber(7)
                .prUrl("https://github.com/owner/demo/pull/7")
                .submitterUserId(42L)
                .quotaDate("20261227")
                .workerId("w1")
                .fenceToken(1L)
                .status("FETCHING_PR")
                .build();

        service.executeClaimedReview(claimed);

        ArgumentCaptor<String> errMsgCaptor = ArgumentCaptor.forClass(String.class);
        verify(prReviewRecordMapper).markFailedWithFence(eq(reviewId), eq(1L), errMsgCaptor.capture());
        assertThat(errMsgCaptor.getValue()).contains("findings");
        // 绝不写入 COMPLETED 终态，避免被同 headCommitSha 复用
        verify(prReviewRecordMapper, never()).update(eq(null), any());
        // 既有策略：任务 FAILED 时不退还每日 AI 额度（模型已实际消耗）
        verify(rateLimitAndQuotaService, never()).refundDailyAiQuota(any(), any());

        ArgumentCaptor<IndexJobEvent> eventCaptor = ArgumentCaptor.forClass(IndexJobEvent.class);
        verify(taskEventService, times(5)).publish(eventCaptor.capture());
        List<IndexJobEvent> events = eventCaptor.getAllValues();
        assertThat(events.get(events.size() - 1).getStage()).isEqualTo("FAILED");
    }

    @Test
    void shouldFallbackOnToolCallingErrorButRethrowDirectlyOnParseFailureInAgentMode() {
        PrReviewToolExecutor toolExecutor = new PrReviewToolExecutor(codeSymbolMapper, sourceSnippetService, objectMapper);
        PrReviewEngine engine = new PrReviewEngine(llmChatService, objectMapper);
        GitHubPrClient.GitHubPrFile file = new GitHubPrClient.GitHubPrFile(
                "src/App.java", null, "modified", 1, 0, 1, "@@ -1,1 +1,2 @@\n+int x = 1;"
        );
        GitHubPrClient.GitHubPrData prData = buildPrData(20, List.of(file));
        List<UnifiedDiffParser.ParsedDiffFile> diffFiles = diffParser.parseFiles(prData.files());
        PrContextEnricher.EnrichedPrContext ctx = new PrContextEnricher.EnrichedPrContext("CONTEXT_ENHANCED", 2L, "sha-2", List.of());

        // 1. 输出解析两次失败：必须直接抛出 ReviewOutputParseException，不得降级调用单步 generateAnswer
        PrReviewToolExecutor.AgentToolSession session1 = toolExecutor.openRepositorySession(2L, "sha-2");
        when(llmChatService.chatWithTools(anyList(), anyList()))
                .thenReturn(AiMessage.from("not json"))
                .thenReturn(AiMessage.from("{\"summary\":\"still missing findings\"}"));

        assertThatThrownBy(() -> engine.reviewWithAgent(prData, diffFiles, ctx, toolExecutor, session1))
                .isInstanceOf(ReviewOutputParseException.class);
        verify(llmChatService, times(2)).chatWithTools(anyList(), anyList());
        verify(llmChatService, never()).generateAnswer(anyString(), anyString());

        // 2. Tool Calling 网关异常：仍平滑降级为单步审查
        PrReviewToolExecutor.AgentToolSession session2 = toolExecutor.openRepositorySession(2L, "sha-2");
        when(llmChatService.chatWithTools(anyList(), anyList()))
                .thenThrow(new RuntimeException("tool_calls unsupported"));
        when(llmChatService.generateAnswer(anyString(), anyString()))
                .thenReturn("{\"summary\":\"单步降级审查通过\",\"findings\":[]}");

        PrReviewEngine.ReviewEngineResult fallback = engine.reviewWithAgent(prData, diffFiles, ctx, toolExecutor, session2);
        assertThat(fallback.riskLevel()).isEqualTo("CLEAN");
        verify(llmChatService, times(1)).generateAnswer(anyString(), anyString());
    }

    @Test
    void shouldDropFindingsWithFileNotInDiffOrSkippedFileOrPathTraversal() {
        PrReviewEngine engine = new PrReviewEngine(llmChatService, objectMapper);
        GitHubPrClient.GitHubPrFile javaFile = new GitHubPrClient.GitHubPrFile(
                "src/main/java/com/demo/OrderService.java",
                null, "modified", 2, 0, 2,
                "@@ -10,2 +10,4 @@\n     void run() {\n+        doA();\n+        doB();\n     }"
        );
        GitHubPrClient.GitHubPrFile skippedLockFile = new GitHubPrClient.GitHubPrFile(
                "package-lock.json",
                null, "modified", 10, 5, 15,
                "@@ -1,2 +1,2 @@\n-old\n+new"
        );
        List<UnifiedDiffParser.ParsedDiffFile> diffFiles = diffParser.parseFiles(List.of(javaFile, skippedLockFile));
        assertThat(diffFiles.get(1).skipped()).isTrue();

        String rawJson = """
                {
                  "summary": "检查完成",
                  "findings": [
                    {
                      "severity": "P0",
                      "dimension": "SECURITY",
                      "title": "不存在文件中的编造缺陷",
                      "filePath": "src/main/java/com/demo/GhostService.java",
                      "startLine": 11,
                      "endLine": 12,
                      "evidence": "编造路径",
                      "suggestion": "忽略"
                    },
                    {
                      "severity": "P1",
                      "dimension": "SECURITY",
                      "title": "跳过锁文件中的缺陷",
                      "filePath": "package-lock.json",
                      "startLine": 1,
                      "endLine": 2,
                      "evidence": "锁文件已被跳过",
                      "suggestion": "忽略"
                    },
                    {
                      "severity": "P0",
                      "dimension": "SECURITY",
                      "title": "路径穿越缺陷",
                      "filePath": "../../etc/passwd",
                      "startLine": 1,
                      "endLine": 1,
                      "evidence": "非法路径",
                      "suggestion": "忽略"
                    },
                    {
                      "severity": "P2",
                      "dimension": "CODE_QUALITY",
                      "title": "有效文件内的真实规范建议",
                      "filePath": "./src/main/java/com/demo/OrderService.java",
                      "startLine": 11,
                      "endLine": 12,
                      "evidence": "缺少日志记录",
                      "suggestion": "补充关键操作日志"
                    }
                  ]
                }
                """;

        PrReviewEngine.ReviewEngineResult result = engine.parseReviewOutput(rawJson, diffFiles);

        assertThat(result.findings()).hasSize(1);
        assertThat(result.findings().get(0).getFilePath()).isEqualTo("src/main/java/com/demo/OrderService.java");
        assertThat(result.p0Count()).isEqualTo(0);
        assertThat(result.p1Count()).isEqualTo(0);
        assertThat(result.p2Count()).isEqualTo(1);
        assertThat(result.riskLevel()).isEqualTo("LOW");
    }

    @Test
    void shouldDropOutOfRangeLinesAndKeepContextAndAddedLinesWithRecalculatedCountsAndRisk() {
        PrReviewEngine engine = new PrReviewEngine(llmChatService, objectMapper);
        GitHubPrClient.GitHubPrFile javaFile = new GitHubPrClient.GitHubPrFile(
                "src/main/java/com/demo/OrderService.java",
                null, "modified", 3, 0, 3,
                """
                @@ -10,3 +10,5 @@ public class OrderService {
                     public void createOrder() {
                +        callA();
                +        callB();
                     }
                 }
                @@ -40,2 +42,3 @@ public class OrderService {
                     public void cancelOrder() {
                +        releaseLock();
                     }
                """
        );
        List<UnifiedDiffParser.ParsedDiffFile> diffFiles = diffParser.parseFiles(List.of(javaFile));

        // Hunk 1 新行范围: [10, 14]（L10 为 CONTEXT 行，L11-12 为 ADD 行）
        // Hunk 2 新行范围: [42, 44]（L43 为 ADD 行）
        String rawJson = """
                {
                  "summary": "发现多条问题",
                  "findings": [
                    {
                      "severity": "P0",
                      "dimension": "SECURITY",
                      "title": "早于 Hunk 1 的越界行",
                      "filePath": "src/main/java/com/demo/OrderService.java",
                      "startLine": 1,
                      "endLine": 9,
                      "evidence": "越界",
                      "suggestion": "无"
                    },
                    {
                      "severity": "P0",
                      "dimension": "CONCURRENCY_TRANSACTION",
                      "title": "两段 Hunk 空隙中的越界行",
                      "filePath": "src/main/java/com/demo/OrderService.java",
                      "startLine": 20,
                      "endLine": 35,
                      "evidence": "越界",
                      "suggestion": "无"
                    },
                    {
                      "severity": "P0",
                      "dimension": "PERFORMANCE",
                      "title": "晚于 Hunk 2 的越界行",
                      "filePath": "src/main/java/com/demo/OrderService.java",
                      "startLine": 50,
                      "endLine": 60,
                      "evidence": "越界",
                      "suggestion": "无"
                    },
                    {
                      "severity": "P1",
                      "dimension": "CONCURRENCY_TRANSACTION",
                      "title": "命中 Hunk 1 上下文行",
                      "filePath": "src/main/java/com/demo/OrderService.java",
                      "startLine": 10,
                      "endLine": 10,
                      "evidence": "方法入口缺少事务边界控制",
                      "suggestion": "调整事务范围"
                    },
                    {
                      "severity": "P2",
                      "dimension": "CODE_QUALITY",
                      "title": "命中 Hunk 2 新增行",
                      "filePath": "src/main/java/com/demo/OrderService.java",
                      "startLine": 43,
                      "endLine": 43,
                      "evidence": "releaseLock 建议置于 finally 块",
                      "suggestion": "移入 finally 保障释放"
                    }
                  ]
                }
                """;

        PrReviewEngine.ReviewEngineResult result = engine.parseReviewOutput(rawJson, diffFiles);

        assertThat(result.findings()).hasSize(2);
        assertThat(result.findings()).extracting("title")
                .containsExactly("命中 Hunk 1 上下文行", "命中 Hunk 2 新增行");
        // 所有 P0 均越界被过滤，统计计数与风险等级必须按过滤后重新计算为 MEDIUM
        assertThat(result.p0Count()).isEqualTo(0);
        assertThat(result.p1Count()).isEqualTo(1);
        assertThat(result.p2Count()).isEqualTo(1);
        assertThat(result.riskLevel()).isEqualTo("MEDIUM");
    }

    @Test
    void shouldRetainFindingsOnPureDeletionHunkWithoutFalseDropping() {
        PrReviewEngine engine = new PrReviewEngine(llmChatService, objectMapper);
        // 文件中部纯删除 hunk: newStartLine=9, newLineCount=0 -> 允许邻近新行 [9, 10]
        GitHubPrClient.GitHubPrFile middleDeletion = new GitHubPrClient.GitHubPrFile(
                "src/main/java/com/demo/AuthFilter.java",
                null, "modified", 0, 3, 3,
                "@@ -10,3 +9,0 @@\n-        if (!authService.verify(token)) {\n-            throw new SecurityException();\n-        }"
        );
        // 整文件删除 hunk: newStartLine=0, newLineCount=0 -> 锚定 [1, 1]
        GitHubPrClient.GitHubPrFile fullDeletion = new GitHubPrClient.GitHubPrFile(
                "src/main/java/com/demo/LegacyGuard.java",
                null, "removed", 0, 4, 4,
                "@@ -1,4 +0,0 @@\n-public class LegacyGuard {\n-    void check() {}\n-}\n-"
        );
        List<UnifiedDiffParser.ParsedDiffFile> diffFiles = diffParser.parseFiles(List.of(middleDeletion, fullDeletion));

        String rawJson = """
                {
                  "summary": "删除了关键鉴权逻辑",
                  "findings": [
                    {
                      "severity": "P0",
                      "dimension": "SECURITY",
                      "title": "误删令牌鉴权校验逻辑",
                      "filePath": "src/main/java/com/demo/AuthFilter.java",
                      "startLine": 9,
                      "endLine": 10,
                      "evidence": "删除了 token 验签检查，导致鉴权绕过",
                      "suggestion": "恢复 authService.verify(token) 校验"
                    },
                    {
                      "severity": "P1",
                      "dimension": "SECURITY",
                      "title": "纯删除 hunk 上明显越界的编造行号",
                      "filePath": "src/main/java/com/demo/AuthFilter.java",
                      "startLine": 80,
                      "endLine": 85,
                      "evidence": "远离删除点的编造位置",
                      "suggestion": "忽略"
                    },
                    {
                      "severity": "P1",
                      "dimension": "CODE_QUALITY",
                      "title": "整文件删除安全守卫类",
                      "filePath": "src/main/java/com/demo/LegacyGuard.java",
                      "startLine": 1,
                      "endLine": 1,
                      "evidence": "删除整个守卫类前未确认上游调用已清理",
                      "suggestion": "核对所有调用方是否已迁移"
                    }
                  ]
                }
                """;

        PrReviewEngine.ReviewEngineResult result = engine.parseReviewOutput(rawJson, diffFiles);

        assertThat(result.findings()).hasSize(2);
        assertThat(result.findings()).extracting("title")
                .containsExactly("误删令牌鉴权校验逻辑", "整文件删除安全守卫类");
        assertThat(result.p0Count()).isEqualTo(1);
        assertThat(result.p1Count()).isEqualTo(1);
        assertThat(result.p2Count()).isEqualTo(0);
        assertThat(result.riskLevel()).isEqualTo("HIGH");
    }

    @Test
    void shouldExplainFilteredCountAndAvoidCleanWhenAllModelFindingsAreDropped() {
        PrReviewEngine engine = new PrReviewEngine(llmChatService, objectMapper);
        GitHubPrClient.GitHubPrFile file = new GitHubPrClient.GitHubPrFile(
                "src/main/java/com/demo/OrderService.java",
                null, "modified", 1, 0, 1,
                "@@ -10,2 +10,3 @@\n     void run() {\n+        log.info(\"ok\");\n     }"
        );
        List<UnifiedDiffParser.ParsedDiffFile> diffFiles = diffParser.parseFiles(List.of(file));

        String rawJson = """
                {
                  "summary": "发现 2 项严重风险，禁止合入。",
                  "findings": [
                    {
                      "severity": "P0",
                      "dimension": "SECURITY",
                      "title": "幻觉文件缺陷",
                      "filePath": "src/main/java/com/demo/NotInDiff.java",
                      "startLine": 10,
                      "endLine": 12,
                      "evidence": "不存在于 Diff",
                      "suggestion": "修复"
                    },
                    {
                      "severity": "P1",
                      "dimension": "PERFORMANCE",
                      "title": "严重越界行号缺陷",
                      "filePath": "src/main/java/com/demo/OrderService.java",
                      "startLine": 900,
                      "endLine": 910,
                      "evidence": "不在任何 Hunk 范围内",
                      "suggestion": "修复"
                    }
                  ]
                }
                """;

        PrReviewEngine.ReviewEngineResult result = engine.parseReviewOutput(rawJson, diffFiles);

        assertThat(result.findings()).isEmpty();
        assertThat(result.p0Count()).isEqualTo(0);
        assertThat(result.p1Count()).isEqualTo(0);
        assertThat(result.p2Count()).isEqualTo(0);
        assertThat(result.riskLevel()).isNotEqualTo("CLEAN");
        assertThat(result.riskLevel()).isEqualTo("LOW");
        assertThat(result.summary())
                .contains("2 条缺陷")
                .contains("过滤");
    }

    private GitHubPrClient.GitHubPrData buildPrData(int prNumber, List<GitHubPrClient.GitHubPrFile> files) {
        return new GitHubPrClient.GitHubPrData(
                "owner", "demo", "owner/demo", prNumber,
                "https://github.com/owner/demo/pull/" + prNumber,
                "feat: sample change", "", "open", "dev", "main", "feat/sample",
                "base1", "head2", 2, 0, files.size(), false, files
        );
    }

    private PrReviewService createPrReviewService() {
        HostingHostWhitelistValidator whitelist = HostingHostWhitelistValidator.withDefaultProperties();
        GitHubHostingProvider githubProvider = new GitHubHostingProvider(
                new GitHubUrlValidator(whitelist), gitRepositoryService, gitHubPrClient);
        CodeHostingProviderRegistry registry = new CodeHostingProviderRegistry(whitelist, List.of(githubProvider));

        lenient().when(heartbeatManager.registerPrReviewLease(anyString(), any(), anyString(), any(), anyString(), anyLong(), any()))
                .thenReturn(leaseHandle);
        lenient().when(leaseHandle.isLost()).thenReturn(false);

        PlatformTransactionManager txManager = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
            }

            @Override
            public void rollback(TransactionStatus status) {
            }
        };
        return new PrReviewService(
                registry, diffParser, prContextEnricher, mockedToolExecutor, mockedReviewEngine,
                renderer, repoIndexPipelineService, wakeupPublisher, heartbeatManager, taskEventService,
                redisMutexLock, rateLimitAndQuotaService, repoProjectMapper, codeSymbolMapper,
                prReviewRecordMapper, new TransactionTemplate(txManager),
                pipelineTraceService, llmChatService, objectMapper
        );
    }
}

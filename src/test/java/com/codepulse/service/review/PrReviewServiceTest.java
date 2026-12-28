package com.codepulse.service.review;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.codepulse.dto.IndexJobEvent;
import com.codepulse.dto.PrReviewDetailVO;
import com.codepulse.dto.PrReviewFindingVO;
import com.codepulse.dto.SubmitPrReviewRequest;
import com.codepulse.entity.PrReviewRecord;
import com.codepulse.entity.RepoProject;
import com.codepulse.enums.RepoStatus;
import com.codepulse.exception.BusinessException;
import com.codepulse.mapper.CodeSymbolMapper;
import com.codepulse.mapper.PrReviewRecordMapper;
import com.codepulse.mapper.RepoProjectMapper;
import com.codepulse.service.auth.AuthContext;
import com.codepulse.service.auth.AuthPrincipal;
import com.codepulse.service.event.TaskEventService;
import com.codepulse.service.git.CodeHostingProviderRegistry;
import com.codepulse.service.git.GitHubHostingProvider;
import com.codepulse.service.git.GitHubUrlValidator;
import com.codepulse.service.git.GitRepositoryService;
import com.codepulse.service.git.HostingHostWhitelistValidator;
import com.codepulse.service.index.RepoIndexPipelineService;
import com.codepulse.service.qa.LlmChatService;
import com.codepulse.service.queue.JobLeaseHeartbeatManager;
import com.codepulse.service.queue.JobQueueWakeupPublisher;
import com.codepulse.service.security.RateLimitAndQuotaService;
import com.codepulse.service.security.RedisMutexLock;
import com.codepulse.service.trace.PipelineTraceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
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
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PR 异步智能审查编排服务单元测试（持久化租约队列、进行中幂等复用退额、Head Commit 零消耗复用按日退额与围栏 CAS）。
 */
@ExtendWith(MockitoExtension.class)
class PrReviewServiceTest {

    private final UnifiedDiffParser diffParser = new UnifiedDiffParser();
    private final PrReportMarkdownRenderer renderer = new PrReportMarkdownRenderer();
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Mock
    private GitRepositoryService gitRepositoryService;
    @Mock
    private GitHubPrClient gitHubPrClient;
    @Mock
    private PrContextEnricher prContextEnricher;
    @Mock
    private PrReviewToolExecutor prReviewToolExecutor;
    @Mock
    private PrReviewEngine prReviewEngine;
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
    private CodeSymbolMapper codeSymbolMapper;
    @Mock
    private PrReviewRecordMapper prReviewRecordMapper;
    @Mock
    private PipelineTraceService pipelineTraceService;
    @Mock
    private LlmChatService llmChatService;

    @BeforeAll
    static void initMyBatisLambdaCache() {
        MybatisConfiguration cfg = new MybatisConfiguration();
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(cfg, ""), RepoProject.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(cfg, ""), PrReviewRecord.class);
    }

    @AfterEach
    void clearContext() {
        AuthContext.clear();
    }

    private TransactionTemplate noopTransactionTemplate() {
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
        return new TransactionTemplate(txManager);
    }

    private PrReviewService createService() {
        HostingHostWhitelistValidator whitelist = HostingHostWhitelistValidator.withDefaultProperties();
        GitHubHostingProvider githubProvider = new GitHubHostingProvider(
                new GitHubUrlValidator(whitelist), gitRepositoryService, gitHubPrClient);
        CodeHostingProviderRegistry registry = new CodeHostingProviderRegistry(whitelist, List.of(githubProvider));

        lenient().when(heartbeatManager.registerPrReviewLease(anyString(), any(), anyString(), any(), anyString(), anyLong(), any()))
                .thenReturn(leaseHandle);
        lenient().when(leaseHandle.isLost()).thenReturn(false);

        return new PrReviewService(
                registry, diffParser, prContextEnricher, prReviewToolExecutor, prReviewEngine,
                renderer, repoIndexPipelineService, wakeupPublisher, heartbeatManager, taskEventService,
                redisMutexLock, rateLimitAndQuotaService, repoProjectMapper, codeSymbolMapper,
                prReviewRecordMapper, noopTransactionTemplate(),
                pipelineTraceService, llmChatService, objectMapper
        );
    }

    @Test
    void shouldReuseInFlightPrReviewIdempotentlyAndRefundQuotaOnDuplicateSubmit() throws Exception {
        AuthContext.set(new AuthPrincipal(11L, "alice", "Alice", "USER", "LOCAL_PASSWORD"));
        AuthContext.setQuotaDate("20261227");

        PrReviewService service = createService();
        RedisMutexLock.LockHandle handle = new RedisMutexLock.LockHandle("codepulse:lock:submit-pr:owner/demo:7", "t1");

        when(repoProjectMapper.selectOne(any())).thenReturn(null);
        when(redisMutexLock.tryLock(eq("codepulse:lock:submit-pr:owner/demo:7"), any(), any())).thenReturn(handle);

        when(prReviewRecordMapper.selectOne(any())).thenReturn(PrReviewRecord.builder()
                .reviewId("prrev-inflight99")
                .repoKey("owner/demo")
                .prNumber(7)
                .prUrl("https://github.com/owner/demo/pull/7")
                .status("REVIEWING")
                .summary("PR Review Agent 正在审查中...")
                .findingsJson("[]")
                .contextsJson("[]")
                .build());

        PrReviewDetailVO reused = service.submitAsyncReview(SubmitPrReviewRequest.builder()
                .prUrl("https://github.com/owner/demo/pull/7")
                .build());

        assertThat(reused.getReviewId()).isEqualTo("prrev-inflight99");
        assertThat(reused.getStatus()).isEqualTo("REVIEWING");
        assertThat(reused.getEventsUrl()).isEqualTo("/api/pr-reviews/prrev-inflight99/events");
        verify(prReviewRecordMapper, never()).insert(any(PrReviewRecord.class));
        verify(wakeupPublisher, never()).notifyPrReviewQueued();
        verify(rateLimitAndQuotaService).refundDailyAiQuota(11L, "20261227");
        verify(redisMutexLock).unlock(handle);
    }

    @Test
    void shouldSubmitAsyncReviewAndExecuteClaimedReviewReusingReadyIndex() throws Exception {
        PrReviewService service = createService();

        RepoProject readyRepo = RepoProject.builder()
                .id(10L)
                .repoKey("owner/demo")
                .activeCommitSha("base1")
                .status(RepoStatus.READY.name())
                .build();
        RedisMutexLock.LockHandle handle = new RedisMutexLock.LockHandle("codepulse:lock:submit-pr:owner/demo:7", "t2");
        when(repoProjectMapper.selectOne(any())).thenReturn(readyRepo);
        when(repoProjectMapper.selectById(10L)).thenReturn(readyRepo);
        when(redisMutexLock.tryLock(eq("codepulse:lock:submit-pr:owner/demo:7"), any(), any())).thenReturn(handle);
        when(prReviewRecordMapper.selectOne(any())).thenReturn(null);

        PrReviewDetailVO accepted = service.submitAsyncReview(SubmitPrReviewRequest.builder()
                .prUrl("https://github.com/owner/demo/pull/7")
                .build());

        assertThat(accepted.getReviewId()).startsWith("prrev-");
        assertThat(accepted.getStatus()).isEqualTo("QUEUED");
        assertThat(accepted.getEventsUrl()).isEqualTo("/api/pr-reviews/" + accepted.getReviewId() + "/events");

        ArgumentCaptor<PrReviewRecord> insertedCaptor = ArgumentCaptor.forClass(PrReviewRecord.class);
        verify(prReviewRecordMapper).insert(insertedCaptor.capture());
        verify(wakeupPublisher).notifyPrReviewQueued();

        String reviewId = accepted.getReviewId();
        PrReviewRecord claimed = insertedCaptor.getValue();
        claimed.setFenceToken(1L);
        claimed.setWorkerId("worker-1");
        claimed.setStatus("FETCHING_PR");

        when(prReviewRecordMapper.updateStatusWithFence(eq(reviewId), eq(1L), anyString(), anyString())).thenReturn(1);
        when(prReviewRecordMapper.update(eq(null), any())).thenReturn(1);
        when(prReviewRecordMapper.selectOne(any()))
                .thenReturn(null)
                .thenReturn(PrReviewRecord.builder()
                        .reviewId(reviewId)
                        .repoId(10L)
                        .repoKey("owner/demo")
                        .prNumber(7)
                        .prUrl("https://github.com/owner/demo/pull/7")
                        .status("COMPLETED")
                        .reportMarkdown("# Report")
                        .build());
        when(pipelineTraceService.nextTraceId()).thenReturn("tr-pr-1");
        when(llmChatService.getChatModelName()).thenReturn("deepseek-ai/DeepSeek-V3.2");

        GitHubPrClient.GitHubPrFile file = new GitHubPrClient.GitHubPrFile(
                "src/App.java", null, "modified", 2, 1, 3, "@@ -1,2 +1,3 @@\n-old\n+new\n+line"
        );
        GitHubPrClient.GitHubPrData prData = new GitHubPrClient.GitHubPrData(
                "owner", "demo", "owner/demo", 7, "https://github.com/owner/demo/pull/7",
                "fix: lock issue", "", "open", "dev", "main", "fix/lock",
                "base1", "head2", 2, 1, 1, false, List.of(file)
        );
        when(gitHubPrClient.fetchPullRequest(any())).thenReturn(prData);

        PrContextEnricher.EnrichedPrContext enriched = new PrContextEnricher.EnrichedPrContext(
                "CONTEXT_ENHANCED", 10L, "base1", List.of());
        when(prContextEnricher.enrich(eq(prData), any(), eq(readyRepo), eq("base1"))).thenReturn(enriched);

        PrReviewToolExecutor.AgentToolSession emptySession = PrReviewToolExecutor.AgentToolSession.empty();
        when(prReviewToolExecutor.openRepositorySession(eq(10L), eq("base1"), any())).thenReturn(emptySession);

        PrReviewFindingVO finding = PrReviewFindingVO.builder()
                .severity("P0")
                .severityLabel("阻断合入")
                .dimension("CONCURRENCY_TRANSACTION")
                .dimensionLabel("并发与事务")
                .title("事务失效")
                .filePath("src/App.java")
                .startLine(1)
                .endLine(3)
                .citationTag("[src/App.java:L1-L3]")
                .evidence("同类自调用绕过代理")
                .suggestion("拆分 Service Bean")
                .build();
        when(prReviewEngine.reviewWithAgent(eq(prData), any(), eq(enriched), eq(prReviewToolExecutor), eq(emptySession)))
                .thenReturn(new PrReviewEngine.ReviewEngineResult("发现 P0 事务失效缺陷", "HIGH", List.of(finding), 1, 0, 0, 2, List.of("lookup_method_callees")));

        service.executeClaimedReview(claimed);

        verify(repoIndexPipelineService, never()).ensureRepositoryIndexed(anyString(), anyString(), anyString(), anyString());
        verify(pipelineTraceService).recordAsync(any());
        verify(heartbeatManager).unregister(leaseHandle);

        ArgumentCaptor<IndexJobEvent> eventCaptor = ArgumentCaptor.forClass(IndexJobEvent.class);
        verify(taskEventService, atLeast(5)).publish(eventCaptor.capture());
        List<IndexJobEvent> events = eventCaptor.getAllValues();
        assertThat(events.get(events.size() - 1).getStage()).isEqualTo("COMPLETED");
        assertThat(events.get(events.size() - 1).getProgress()).isEqualTo(100);

        PrReviewService.ReportDownloadPayload payload = service.downloadReport(reviewId);
        assertThat(payload.origin()).isEqualTo("DATABASE");
        assertThat(payload.markdown()).contains("# Report");
    }

    @Test
    void shouldReuseCompletedReviewWithZeroLlmCallsAndRefundOriginalQuotaDate() throws Exception {
        PrReviewService service = createService();
        String reviewId = "prrev-reuse-head";

        RepoProject readyRepo = RepoProject.builder()
                .id(10L)
                .repoKey("owner/demo")
                .activeCommitSha("base1")
                .status(RepoStatus.READY.name())
                .build();
        when(repoProjectMapper.selectById(10L)).thenReturn(readyRepo);

        PrReviewRecord previousDone = PrReviewRecord.builder()
                .reviewId("prrev-old-done")
                .repoId(10L)
                .repoKey("owner/demo")
                .prNumber(7)
                .headCommitSha("head2")
                .indexedCommitSha("base1")
                .riskLevel("MEDIUM")
                .p0Count(0)
                .p1Count(1)
                .p2Count(0)
                .status("COMPLETED")
                .summary("复用历史结果")
                .findingsJson("[]")
                .contextsJson("[]")
                .reportMarkdown("# Cached Report")
                .build();
        when(prReviewRecordMapper.selectOne(any())).thenReturn(previousDone);
        when(prReviewRecordMapper.updateStatusWithFence(eq(reviewId), eq(1L), anyString(), anyString())).thenReturn(1);
        when(prReviewRecordMapper.update(eq(null), any())).thenReturn(1);

        GitHubPrClient.GitHubPrFile file = new GitHubPrClient.GitHubPrFile(
                "src/App.java", null, "modified", 1, 0, 1, "@@ -1,1 +1,2 @@\n+int a = 1;"
        );
        GitHubPrClient.GitHubPrData prData = new GitHubPrClient.GitHubPrData(
                "owner", "demo", "owner/demo", 7, "https://github.com/owner/demo/pull/7",
                "fix: lock issue", "", "open", "dev", "main", "fix/lock",
                "base1", "head2", 1, 0, 1, false, List.of(file)
        );
        when(gitHubPrClient.fetchPullRequest(any())).thenReturn(prData);

        PrReviewRecord claimed = PrReviewRecord.builder()
                .reviewId(reviewId)
                .repoId(10L)
                .repoKey("owner/demo")
                .prNumber(7)
                .prUrl("https://github.com/owner/demo/pull/7")
                .forceReview(false)
                .submitterUserId(42L)
                .quotaDate("20261226")
                .workerId("w1")
                .fenceToken(1L)
                .status("FETCHING_PR")
                .build();

        service.executeClaimedReview(claimed);

        verify(prContextEnricher, never()).enrich(any(), any(), any(), any());
        verify(prReviewEngine, never()).reviewWithAgent(any(), any(), any(), any(), any());
        verify(prReviewEngine, never()).review(any(), any(), any());
        // 严格按入队固化的 quotaDate 退额，即使跨零点也不退错日
        verify(rateLimitAndQuotaService).refundDailyAiQuota(42L, "20261226");
        verify(heartbeatManager).unregister(leaseHandle);
    }

    @Test
    void shouldExposeCacheHitMetadataInReviewDetailAndSummary() {
        PrReviewService service = createService();
        PrReviewRecord cachedRecord = PrReviewRecord.builder()
                .reviewId("prrev-cached-1")
                .repoId(10L)
                .repoKey("owner/demo")
                .prNumber(6)
                .prUrl("https://github.com/owner/demo/pull/6")
                .contextMode("CONTEXT_ENHANCED")
                .cacheHit(true)
                .reusedFromReviewId("prrev-origin-1")
                .riskLevel("HIGH")
                .status("COMPLETED")
                .findingsJson("[]")
                .contextsJson("[]")
                .reviewCostMs(3200L)
                .build();
        when(prReviewRecordMapper.selectOne(any())).thenReturn(cachedRecord);
        when(prReviewRecordMapper.selectList(any())).thenReturn(List.of(cachedRecord));

        PrReviewDetailVO detail = service.getReviewDetail("prrev-cached-1");
        assertThat(detail.getCacheHit()).isTrue();
        assertThat(detail.getReusedFromReviewId()).isEqualTo("prrev-origin-1");

        var summaries = service.listReviews("owner/demo");
        assertThat(summaries).hasSize(1);
        assertThat(summaries.get(0).getCacheHit()).isTrue();
        assertThat(summaries.get(0).getReusedFromReviewId()).isEqualTo("prrev-origin-1");
    }

    @Test
    void shouldAutoIndexRepositoryWhenNotReadyDuringAsyncReview() throws Exception {
        PrReviewService service = createService();
        String reviewId = "prrev-autoindex1";

        when(prReviewRecordMapper.updateStatusWithFence(eq(reviewId), eq(1L), anyString(), anyString())).thenReturn(1);
        when(prReviewRecordMapper.update(eq(null), any())).thenReturn(1);
        when(prReviewRecordMapper.selectOne(any())).thenReturn(null);
        when(repoProjectMapper.selectOne(any())).thenReturn(null);

        GitHubPrClient.GitHubPrFile file = new GitHubPrClient.GitHubPrFile(
                "src/Order.java", null, "modified", 1, 0, 1, "@@ -1,1 +1,2 @@\n+int x = 1;"
        );
        GitHubPrClient.GitHubPrData prData = new GitHubPrClient.GitHubPrData(
                "owner", "newrepo", "owner/newrepo", 9, "https://github.com/owner/newrepo/pull/9",
                "feat: order", "", "open", "dev", "main", "feat/order",
                "base999", "head999", 1, 0, 1, false, List.of(file)
        );
        when(gitHubPrClient.fetchPullRequest(any())).thenReturn(prData);

        RepoProject newlyIndexed = RepoProject.builder()
                .id(20L)
                .repoKey("owner/newrepo")
                .activeCommitSha("base999")
                .status(RepoStatus.READY.name())
                .build();
        when(repoIndexPipelineService.ensureRepositoryIndexed("https://github.com/owner/newrepo", "owner/newrepo", "main", "base999"))
                .thenReturn(new RepoIndexPipelineService.EnsuredIndexResult(newlyIndexed, "base999"));

        PrContextEnricher.EnrichedPrContext enriched = new PrContextEnricher.EnrichedPrContext(
                "CONTEXT_ENHANCED", 20L, "base999", List.of());
        when(prContextEnricher.enrich(eq(prData), any(), eq(newlyIndexed), eq("base999"))).thenReturn(enriched);
        PrReviewToolExecutor.AgentToolSession session = PrReviewToolExecutor.AgentToolSession.empty();
        when(prReviewToolExecutor.openRepositorySession(eq(20L), eq("base999"), any())).thenReturn(session);
        when(prReviewEngine.reviewWithAgent(eq(prData), any(), eq(enriched), eq(prReviewToolExecutor), eq(session)))
                .thenReturn(new PrReviewEngine.ReviewEngineResult("代码良好", "CLEAN", List.of(), 0, 0, 0));
        when(pipelineTraceService.nextTraceId()).thenReturn("tr-pr-2");
        when(llmChatService.getChatModelName()).thenReturn("deepseek-ai/DeepSeek-V3.2");

        PrReviewRecord claimed = PrReviewRecord.builder()
                .reviewId(reviewId)
                .repoKey("owner/newrepo")
                .prNumber(9)
                .prUrl("https://github.com/owner/newrepo/pull/9")
                .workerId("w1")
                .fenceToken(1L)
                .status("FETCHING_PR")
                .build();

        service.executeClaimedReview(claimed);

        verify(repoIndexPipelineService).ensureRepositoryIndexed("https://github.com/owner/newrepo", "owner/newrepo", "main", "base999");
        verify(heartbeatManager).unregister(leaseHandle);
    }

    @Test
    void shouldRejectCrossRepositoryExplicitRepoIdBinding() {
        PrReviewService service = createService();
        when(repoProjectMapper.selectById(99L))
                .thenReturn(RepoProject.builder().id(99L).repoKey("other/repo").build());

        assertThatThrownBy(() -> service.submitAsyncReview(SubmitPrReviewRequest.builder()
                .prUrl("https://github.com/owner/demo/pull/7")
                .repoId(99L)
                .build()))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getCode())
                .isEqualTo(400);
    }
}

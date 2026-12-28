package com.codepulse.service.index;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.codepulse.dto.SubmitRepoIndexRequest;
import com.codepulse.dto.SubmitRepoIndexResponse;
import com.codepulse.entity.IndexJob;
import com.codepulse.entity.RepoProject;
import com.codepulse.enums.IndexJobStage;
import com.codepulse.enums.RepoStatus;
import com.codepulse.exception.BusinessException;
import com.codepulse.mapper.CodeSymbolMapper;
import com.codepulse.mapper.IndexJobMapper;
import com.codepulse.mapper.RepoProjectMapper;
import com.codepulse.service.auth.AuthContext;
import com.codepulse.service.auth.AuthPrincipal;
import com.codepulse.service.event.TaskEventService;
import com.codepulse.service.git.CodeHostingProviderRegistry;
import com.codepulse.service.git.GitHubHostingProvider;
import com.codepulse.service.git.GitHubUrlValidator;
import com.codepulse.service.git.GitRepositoryService;
import com.codepulse.service.git.HostingHostWhitelistValidator;
import com.codepulse.service.queue.JobQueueWakeupPublisher;
import com.codepulse.service.review.GitHubPrClient;
import com.codepulse.service.security.RateLimitAndQuotaService;
import com.codepulse.service.security.RedisMutexLock;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 仓库索引受理应用服务单元测试（验证短提交锁原子判重、同 Commit 幂等复用退额、辅助任务原子升级与持久化入队唤醒）。
 */
@ExtendWith(MockitoExtension.class)
class RepoIndexAppServiceTest {

    @Mock
    private GitRepositoryService gitRepositoryService;
    @Mock
    private GitHubPrClient gitHubPrClient;
    @Mock
    private JobQueueWakeupPublisher wakeupPublisher;
    @Mock
    private TaskEventService taskEventService;
    @Mock
    private RedisMutexLock redisMutexLock;
    @Mock
    private RateLimitAndQuotaService rateLimitAndQuotaService;
    @Mock
    private TransactionTemplate transactionTemplate;
    @Mock
    private RepoProjectMapper repoProjectMapper;
    @Mock
    private IndexJobMapper indexJobMapper;
    @Mock
    private CodeSymbolMapper codeSymbolMapper;

    private RepoIndexAppService appService;

    @BeforeAll
    static void initMyBatisPlusCache() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, RepoProject.class);
        TableInfoHelper.initTableInfo(assistant, IndexJob.class);
    }

    @BeforeEach
    void setUp() {
        HostingHostWhitelistValidator whitelist = HostingHostWhitelistValidator.withDefaultProperties();
        GitHubHostingProvider githubProvider = new GitHubHostingProvider(
                new GitHubUrlValidator(whitelist), gitRepositoryService, gitHubPrClient);
        CodeHostingProviderRegistry registry = new CodeHostingProviderRegistry(whitelist, List.of(githubProvider));

        appService = new RepoIndexAppService(
                registry,
                wakeupPublisher,
                taskEventService,
                redisMutexLock,
                rateLimitAndQuotaService,
                transactionTemplate,
                repoProjectMapper,
                indexJobMapper,
                codeSymbolMapper,
                new ObjectMapper()
        );
    }

    @AfterEach
    void clearContext() {
        AuthContext.clear();
    }

    @Test
    void shouldReject409WhenSubmitMutexLockCannotBeAcquired() throws Exception {
        SubmitRepoIndexRequest req = new SubmitRepoIndexRequest();
        req.setRepoUrl("https://github.com/owner/demo");

        when(gitRepositoryService.resolveRemoteHead(any(), anyString()))
                .thenReturn(new GitRepositoryService.RemoteHeadInfo("main", "sha1234567890"));
        when(redisMutexLock.tryLock(anyString(), any(), any())).thenReturn(null);

        assertThatThrownBy(() -> appService.submitIndexJob(req))
                .isInstanceOf(BusinessException.class)
                .extracting("code")
                .isEqualTo(409);

        verify(wakeupPublisher, never()).notifyIndexQueued();
    }

    @Test
    void shouldReject409WhenSameRepoCommitActivatingJobIsActive() throws Exception {
        SubmitRepoIndexRequest req = new SubmitRepoIndexRequest();
        req.setRepoUrl("https://github.com/owner/demo");

        RedisMutexLock.LockHandle handle = new RedisMutexLock.LockHandle("submit-lock", "tok-1");
        when(gitRepositoryService.resolveRemoteHead(any(), anyString()))
                .thenReturn(new GitRepositoryService.RemoteHeadInfo("main", "sha1234567890"));
        when(redisMutexLock.tryLock(anyString(), any(), any())).thenReturn(handle);

        stubTransactionExecute();
        when(repoProjectMapper.selectOne(any())).thenReturn(RepoProject.builder()
                .id(7L)
                .repoKey("owner/demo")
                .repoUrl("https://github.com/owner/demo")
                .activeCommitSha("oldsha")
                .status(RepoStatus.INDEXING.name())
                .build());
        when(indexJobMapper.selectOne(any())).thenReturn(IndexJob.builder()
                .id(12L)
                .jobId("job-running-1")
                .activateVersion(true)
                .stage(IndexJobStage.CLONING.name())
                .build());

        assertThatThrownBy(() -> appService.submitIndexJob(req))
                .isInstanceOf(BusinessException.class)
                .extracting("code")
                .isEqualTo(409);

        verify(redisMutexLock).unlock(handle);
        verify(wakeupPublisher, never()).notifyIndexQueued();
    }

    @Test
    void shouldUpgradeInFlightNonActivatingJobAndRefundQuota() throws Exception {
        AuthContext.set(new AuthPrincipal(5L, "alice", "Alice", "USER", "LOCAL_PASSWORD"));
        AuthContext.setQuotaDate("20261227");

        SubmitRepoIndexRequest req = new SubmitRepoIndexRequest();
        req.setRepoUrl("https://github.com/owner/demo");

        RedisMutexLock.LockHandle handle = new RedisMutexLock.LockHandle("submit-lock", "tok-upgrade");
        when(gitRepositoryService.resolveRemoteHead(any(), anyString()))
                .thenReturn(new GitRepositoryService.RemoteHeadInfo("main", "sha1234567890"));
        when(redisMutexLock.tryLock(anyString(), any(), any())).thenReturn(handle);

        stubTransactionExecute();
        when(repoProjectMapper.selectOne(any())).thenReturn(RepoProject.builder()
                .id(7L)
                .repoKey("owner/demo")
                .repoUrl("https://github.com/owner/demo")
                .activeCommitSha("oldsha")
                .status(RepoStatus.READY.name())
                .build());
        when(indexJobMapper.selectOne(any())).thenReturn(IndexJob.builder()
                .id(33L)
                .jobId("job-aux-33")
                .activateVersion(false)
                .stage(IndexJobStage.EMBEDDING.name())
                .progress(65)
                .build());
        when(indexJobMapper.upgradeActivateVersion(33L)).thenReturn(1);

        SubmitRepoIndexResponse resp = appService.submitIndexJob(req);

        assertThat(resp.isAlreadyIndexed()).isFalse();
        assertThat(resp.getJobId()).isEqualTo("job-aux-33");
        assertThat(resp.getStage()).isEqualTo(IndexJobStage.EMBEDDING.name());
        assertThat(resp.getProgress()).isEqualTo(65);
        verify(indexJobMapper).upgradeActivateVersion(33L);
        verify(indexJobMapper, never()).insert(any(IndexJob.class));
        verify(rateLimitAndQuotaService).refundDailyAiQuota(5L, "20261227");
        verify(redisMutexLock).unlock(handle);
    }

    @Test
    void shouldReuseExistingReadyCommitAndRefundQuotaWhenNotForced() throws Exception {
        AuthContext.set(new AuthPrincipal(8L, "bob", "Bob", "USER", "LOCAL_PASSWORD"));
        AuthContext.setQuotaDate("20261227");

        SubmitRepoIndexRequest req = new SubmitRepoIndexRequest();
        req.setRepoUrl("https://github.com/owner/demo");
        req.setForce(false);

        RedisMutexLock.LockHandle handle = new RedisMutexLock.LockHandle("submit-lock", "tok-2");
        when(gitRepositoryService.resolveRemoteHead(any(), anyString()))
                .thenReturn(new GitRepositoryService.RemoteHeadInfo("main", "sha1234567890"));
        when(redisMutexLock.tryLock(anyString(), any(), any())).thenReturn(handle);

        stubTransactionExecute();
        when(repoProjectMapper.selectOne(any())).thenReturn(RepoProject.builder()
                .id(7L)
                .repoKey("owner/demo")
                .repoUrl("https://github.com/owner/demo")
                .defaultBranch("main")
                .activeCommitSha("sha1234567890")
                .status(RepoStatus.READY.name())
                .build());
        when(indexJobMapper.selectOne(any())).thenReturn(IndexJob.builder().jobId("job-prev01").build());

        SubmitRepoIndexResponse resp = appService.submitIndexJob(req);
        assertThat(resp.isAlreadyIndexed()).isTrue();
        assertThat(resp.getStage()).isEqualTo(IndexJobStage.COMPLETED.name());
        assertThat(resp.getJobId()).isEqualTo("job-prev01");
        verify(redisMutexLock).unlock(handle);
        verify(rateLimitAndQuotaService).refundDailyAiQuota(8L, "20261227");
        verify(wakeupPublisher, never()).notifyIndexQueued();
    }

    @Test
    void shouldPersistQueuedJobAndBroadcastWakeupForNewRepo() throws Exception {
        AuthContext.set(new AuthPrincipal(9L, "carol", "Carol", "USER", "20261227".equals("20261227") ? "LOCAL_PASSWORD" : "LOCAL_PASSWORD"));
        AuthContext.setQuotaDate("20261227");

        SubmitRepoIndexRequest req = new SubmitRepoIndexRequest();
        req.setRepoUrl("https://github.com/owner/newrepo");

        RedisMutexLock.LockHandle handle = new RedisMutexLock.LockHandle("submit-lock-new", "tok-3");
        when(gitRepositoryService.resolveRemoteHead(any(), anyString()))
                .thenReturn(new GitRepositoryService.RemoteHeadInfo("main", "sha9999999999"));
        when(redisMutexLock.tryLock(anyString(), any(), any())).thenReturn(handle);

        stubTransactionExecute();
        when(repoProjectMapper.selectOne(any())).thenReturn(null);
        doAnswer(inv -> {
            RepoProject entity = inv.getArgument(0);
            entity.setId(99L);
            return 1;
        }).when(repoProjectMapper).insert(any(RepoProject.class));

        SubmitRepoIndexResponse resp = appService.submitIndexJob(req);

        assertThat(resp.isAlreadyIndexed()).isFalse();
        assertThat(resp.getRepoId()).isEqualTo(99L);
        assertThat(resp.getStage()).isEqualTo(IndexJobStage.QUEUED.name());
        assertThat(resp.getJobId()).startsWith("job-");

        ArgumentCaptor<IndexJob> jobCaptor = ArgumentCaptor.forClass(IndexJob.class);
        verify(indexJobMapper).insert(jobCaptor.capture());
        assertThat(jobCaptor.getValue().getActivateVersion()).isTrue();
        assertThat(jobCaptor.getValue().getSubmitterUserId()).isEqualTo(9L);
        assertThat(jobCaptor.getValue().getQuotaDate()).isEqualTo("20261227");
        assertThat(jobCaptor.getValue().getFenceToken()).isEqualTo(0L);
        verify(wakeupPublisher).notifyIndexQueued();
        verify(redisMutexLock).unlock(handle);
        verify(taskEventService).publish(any());
    }

    @SuppressWarnings("unchecked")
    private void stubTransactionExecute() {
        when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> cb = invocation.getArgument(0);
            return cb.doInTransaction(null);
        });
    }
}

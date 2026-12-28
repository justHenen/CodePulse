package com.codepulse.service.index;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.codepulse.config.AiProperties;
import com.codepulse.config.CodePulseProperties;
import com.codepulse.dto.IndexJobEvent;
import com.codepulse.entity.CodeSymbol;
import com.codepulse.entity.IndexJob;
import com.codepulse.entity.RepoProject;
import com.codepulse.enums.IndexJobStage;
import com.codepulse.enums.RepoStatus;
import com.codepulse.exception.BusinessException;
import com.codepulse.mapper.CodeSymbolMapper;
import com.codepulse.mapper.IndexJobMapper;
import com.codepulse.mapper.RepoProjectMapper;
import com.codepulse.service.event.TaskEventService;
import com.codepulse.service.git.CodeHostingProviderRegistry;
import com.codepulse.service.git.GitHubHostingProvider;
import com.codepulse.service.git.GitHubUrlValidator;
import com.codepulse.service.git.GitRepositoryService;
import com.codepulse.service.git.HostingHostWhitelistValidator;
import com.codepulse.service.parser.GenericCodeSplitter;
import com.codepulse.service.parser.JavaAstCodeParser;
import com.codepulse.service.parser.RepositoryCodeParser;
import com.codepulse.service.queue.JobLeaseHeartbeatManager;
import com.codepulse.service.queue.PersistentJobQueueService;
import com.codepulse.service.retrieval.RetrievalCacheService;
import com.codepulse.service.review.GitHubPrClient;
import com.codepulse.service.vector.EmbeddingService;
import com.codepulse.service.vector.QdrantVectorService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 仓库异步索引管道核心编排测试（MySQL 租约 + Fencing Token CAS + 蓝绿切换 + 版本解耦 + 失败不误删向量）。
 */
@ExtendWith(MockitoExtension.class)
class RepoIndexPipelineServiceTest {

    @Mock
    private PersistentJobQueueService jobQueueService;
    @Mock
    private JobLeaseHeartbeatManager heartbeatManager;
    @Mock
    private JobLeaseHeartbeatManager.LeaseHandle leaseHandle;
    @Mock
    private TransactionTemplate transactionTemplate;
    @Mock
    private RepoProjectMapper repoProjectMapper;
    @Mock
    private IndexJobMapper indexJobMapper;
    @Mock
    private CodeSymbolMapper codeSymbolMapper;
    @Mock
    private GitRepositoryService gitRepositoryService;
    @Mock
    private GitHubPrClient gitHubPrClient;
    @Mock
    private EmbeddingService embeddingService;
    @Mock
    private QdrantVectorService qdrantVectorService;
    @Mock
    private RetrievalCacheService retrievalCacheService;
    @Mock
    private TaskEventService taskEventService;

    private RepoIndexPipelineService pipelineService;
    private RepositoryCodeParser parser;

    @BeforeAll
    static void initMyBatisPlusLambdaCache() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, RepoProject.class);
        TableInfoHelper.initTableInfo(assistant, IndexJob.class);
        TableInfoHelper.initTableInfo(assistant, CodeSymbol.class);
    }

    @BeforeEach
    void setUp() {
        CodePulseProperties props = new CodePulseProperties();
        parser = new RepositoryCodeParser(props, new JavaAstCodeParser(), new GenericCodeSplitter());
        HostingHostWhitelistValidator whitelist = HostingHostWhitelistValidator.withDefaultProperties();
        GitHubHostingProvider githubProvider = new GitHubHostingProvider(
                new GitHubUrlValidator(whitelist), gitRepositoryService, gitHubPrClient);
        CodeHostingProviderRegistry registry = new CodeHostingProviderRegistry(whitelist, List.of(githubProvider));

        pipelineService = new RepoIndexPipelineService(
                jobQueueService,
                heartbeatManager,
                transactionTemplate,
                repoProjectMapper,
                indexJobMapper,
                codeSymbolMapper,
                registry,
                parser,
                embeddingService,
                qdrantVectorService,
                retrievalCacheService,
                taskEventService,
                new AiProperties(),
                props,
                new ObjectMapper()
        );

        lenient().when(heartbeatManager.registerIndexLease(anyString(), any(), anyString(), anyString(), anyString(), anyLong(), any()))
                .thenReturn(leaseHandle);
        lenient().when(leaseHandle.isLost()).thenReturn(false);
    }

    @Test
    void shouldWriteNewCommitVectorsBeforeSwitchingAndCleanOldCommitAfterward(@TempDir Path cloneDir) throws Exception {
        Files.createDirectories(cloneDir.resolve("src/main/java/com/demo"));
        Files.writeString(cloneDir.resolve("src/main/java/com/demo/DemoService.java"), """
                package com.demo;
                public class DemoService {
                    public String ping() {
                        return helper();
                    }
                    private String helper() {
                        return "pong";
                    }
                }
                """);

        IndexJob claimed = sampleClaimedJob(100L, "job-bluegreen-1", "newcommit222", true, 1L);
        stubShortTransactions();

        RepoProject repo = RepoProject.builder()
                .id(10L)
                .repoKey("owner/demo")
                .repoUrl("https://github.com/owner/demo")
                .activeCommitSha("oldcommit111")
                .activeIndexJobId(50L)
                .status(RepoStatus.READY.name())
                .build();
        when(repoProjectMapper.selectById(10L)).thenReturn(repo);
        when(repoProjectMapper.selectByIdForUpdate(10L)).thenReturn(repo);
        when(codeSymbolMapper.countByRepoAndCommit(10L, "newcommit222")).thenReturn(0L);
        when(codeSymbolMapper.selectList(any())).thenReturn(List.of());
        when(indexJobMapper.updateStageWithFence(anyString(), eq(1L), anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(1);
        when(indexJobMapper.selectByJobIdForUpdate("job-bluegreen-1")).thenReturn(claimed);
        when(indexJobMapper.markCompletedWithFence(eq("job-bluegreen-1"), eq(1L), eq("newcommit222"), anyString()))
                .thenReturn(1);

        when(gitRepositoryService.shallowClone(any(), eq("main"), eq("job-bluegreen-1")))
                .thenReturn(new GitRepositoryService.ClonedRepoResult(cloneDir, "main", "newcommit222"));
        when(embeddingService.embedTexts(anyList(), any())).thenAnswer(inv -> {
            List<String> texts = inv.getArgument(0);
            return texts.stream().map(t -> new float[]{0.1f, 0.2f, 0.3f}).toList();
        });

        pipelineService.executeClaimedJob(claimed);

        InOrder order = inOrder(qdrantVectorService, codeSymbolMapper, retrievalCacheService, gitRepositoryService, heartbeatManager);
        order.verify(qdrantVectorService).upsertPoints(anyList());
        order.verify(codeSymbolMapper).insertBatch(anyList());
        order.verify(retrievalCacheService).bumpIndexVersion(10L, "newcommit222");
        order.verify(qdrantVectorService).deleteByRepoAndCommit(10L, "oldcommit111");
        order.verify(gitRepositoryService).cleanupCloneDir(cloneDir);
        order.verify(heartbeatManager).unregister(leaseHandle);

        ArgumentCaptor<IndexJobEvent> eventCaptor = ArgumentCaptor.forClass(IndexJobEvent.class);
        verify(taskEventService, org.mockito.Mockito.atLeast(5)).publish(eventCaptor.capture());
        List<IndexJobEvent> events = eventCaptor.getAllValues();
        assertThat(events.get(events.size() - 1).getStage()).isEqualTo(IndexJobStage.COMPLETED.name());
        assertThat(events.get(events.size() - 1).getProgress()).isEqualTo(100);
    }

    @Test
    void shouldReuseUnchangedVectorsFromOldCommitAndSkipEmbedding(@TempDir Path cloneDir) throws Exception {
        Files.writeString(cloneDir.resolve("README.md"), "# Demo\nUnchanged content line\n");
        RepositoryCodeParser.RepoParseResult parsed = parser.parseRepository(cloneDir);
        assertThat(parsed.chunks()).hasSize(1);
        var chunk = parsed.chunks().get(0);
        String contentHash = sha256(chunk.content());

        IndexJob claimed = sampleClaimedJob(101L, "job-inc-1", "newcommit999", true, 1L);
        stubShortTransactions();

        RepoProject repo = RepoProject.builder()
                .id(10L)
                .repoKey("owner/demo")
                .repoUrl("https://github.com/owner/demo")
                .activeCommitSha("oldcommit111")
                .activeIndexJobId(50L)
                .status(RepoStatus.READY.name())
                .build();
        when(repoProjectMapper.selectById(10L)).thenReturn(repo);
        when(repoProjectMapper.selectByIdForUpdate(10L)).thenReturn(repo);
        when(codeSymbolMapper.countByRepoAndCommit(10L, "newcommit999")).thenReturn(0L);
        when(indexJobMapper.updateStageWithFence(anyString(), eq(1L), anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(1);
        when(indexJobMapper.selectByJobIdForUpdate("job-inc-1")).thenReturn(claimed);
        when(indexJobMapper.markCompletedWithFence(eq("job-inc-1"), eq(1L), eq("newcommit999"), anyString()))
                .thenReturn(1);
        when(gitRepositoryService.shallowClone(any(), eq("main"), eq("job-inc-1")))
                .thenReturn(new GitRepositoryService.ClonedRepoResult(cloneDir, "main", "newcommit999"));

        CodeSymbol oldSymbol = CodeSymbol.builder()
                .pointId("old-point-uuid-1")
                .filePath(chunk.filePath())
                .symbolType(chunk.symbolType().name())
                .qualifiedName(chunk.qualifiedName())
                .signature(chunk.signature())
                .annotations("[]")
                .contentHash(contentHash)
                .build();
        when(codeSymbolMapper.selectList(any())).thenReturn(List.of(oldSymbol));
        when(qdrantVectorService.retrieveVectorsByPointIds(List.of("old-point-uuid-1")))
                .thenReturn(Map.of("old-point-uuid-1", new float[]{0.5f, 0.6f, 0.7f}));

        pipelineService.executeClaimedJob(claimed);

        verify(embeddingService, never()).embedTexts(anyList(), any());
        verify(qdrantVectorService).upsertPoints(anyList());
        verify(qdrantVectorService).deleteByRepoAndCommit(10L, "oldcommit111");
    }

    @Test
    void shouldNeverTouchRepoStatusWhenActivateVersionIsFalse(@TempDir Path cloneDir) throws Exception {
        Files.writeString(cloneDir.resolve("README.md"), "# Old Commit\nPR base commit content\n");

        IndexJob auxJob = sampleClaimedJob(102L, "job-aux-1", "oldbase111", false, 1L);
        stubShortTransactions();

        RepoProject repo = RepoProject.builder()
                .id(10L)
                .repoKey("owner/demo")
                .repoUrl("https://github.com/owner/demo")
                .activeCommitSha("newer222")
                .activeIndexJobId(200L)
                .status(RepoStatus.READY.name())
                .build();
        when(repoProjectMapper.selectById(10L)).thenReturn(repo);
        when(repoProjectMapper.selectByIdForUpdate(10L)).thenReturn(repo);
        when(codeSymbolMapper.countByRepoAndCommit(10L, "oldbase111")).thenReturn(0L);
        when(codeSymbolMapper.selectList(any())).thenReturn(List.of());
        when(indexJobMapper.updateStageWithFence(anyString(), eq(1L), anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(1);
        when(indexJobMapper.selectByJobIdForUpdate("job-aux-1")).thenReturn(auxJob);
        when(indexJobMapper.markCompletedWithFence(eq("job-aux-1"), eq(1L), eq("oldbase111"), anyString()))
                .thenReturn(1);
        when(gitRepositoryService.shallowClone(any(), eq("main"), eq("job-aux-1")))
                .thenReturn(new GitRepositoryService.ClonedRepoResult(cloneDir, "main", "oldbase111"));
        when(embeddingService.embedTexts(anyList(), any())).thenReturn(List.of(new float[]{0.1f, 0.2f}));

        pipelineService.executeClaimedJob(auxJob);

        // activate_version=0 必须写入目标 Commit 符号与向量，但全程绝不更新 cp_repo_project，也绝不删除任何 Qdrant 向量
        verify(codeSymbolMapper).insertBatch(anyList());
        verify(qdrantVectorService).upsertPoints(anyList());
        verify(repoProjectMapper, never()).update(any(), any());
        verify(qdrantVectorService, never()).deleteByRepoAndCommit(anyLong(), anyString());
    }

    @Test
    void shouldAbortSilentlyWithoutDeletingVectorsWhenFenceTokenIsStale(@TempDir Path cloneDir) throws Exception {
        Files.writeString(cloneDir.resolve("README.md"), "# Demo\nFence stale\n");

        IndexJob claimed = sampleClaimedJob(103L, "job-stale-1", "newcommit333", true, 1L);
        stubShortTransactions();

        RepoProject repo = RepoProject.builder()
                .id(10L)
                .repoKey("owner/demo")
                .repoUrl("https://github.com/owner/demo")
                .activeCommitSha("oldcommit111")
                .status(RepoStatus.READY.name())
                .build();
        when(repoProjectMapper.selectById(10L)).thenReturn(repo);
        when(codeSymbolMapper.countByRepoAndCommit(10L, "newcommit333")).thenReturn(0L);
        when(codeSymbolMapper.selectList(any())).thenReturn(List.of());
        when(indexJobMapper.updateStageWithFence(anyString(), eq(1L), anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(1);
        // 模拟终态重读时 fence_token 已被接管者推进到 2
        when(indexJobMapper.selectByJobIdForUpdate("job-stale-1")).thenReturn(IndexJob.builder()
                .id(103L)
                .jobId("job-stale-1")
                .fenceToken(2L)
                .stage(IndexJobStage.CLONING.name())
                .build());
        when(gitRepositoryService.shallowClone(any(), eq("main"), eq("job-stale-1")))
                .thenReturn(new GitRepositoryService.ClonedRepoResult(cloneDir, "main", "newcommit333"));
        when(embeddingService.embedTexts(anyList(), any())).thenReturn(List.of(new float[]{0.1f, 0.2f}));

        pipelineService.executeClaimedJob(claimed);

        verify(codeSymbolMapper, never()).insertBatch(anyList());
        verify(indexJobMapper, never()).markCompletedWithFence(anyString(), anyLong(), anyString(), anyString());
        verify(indexJobMapper, never()).markFailedWithFence(anyString(), anyLong(), anyString());
        verify(retrievalCacheService, never()).bumpIndexVersion(anyLong(), anyString());
        verify(qdrantVectorService, never()).deleteByRepoAndCommit(anyLong(), anyString());
        verify(heartbeatManager).unregister(leaseHandle);
    }

    @Test
    void shouldPreserveOldCommitAndNeverDeleteVectorsWhenEmbeddingFails(@TempDir Path cloneDir) throws Exception {
        Files.writeString(cloneDir.resolve("README.md"), "# Demo\nHello world\n");

        IndexJob claimed = sampleClaimedJob(104L, "job-fail-1", "newcommit333", true, 1L);
        stubShortTransactions();

        RepoProject repo = RepoProject.builder()
                .id(10L)
                .repoKey("owner/demo")
                .repoUrl("https://github.com/owner/demo")
                .activeCommitSha("oldcommit111")
                .status(RepoStatus.INDEXING.name())
                .build();
        when(repoProjectMapper.selectById(10L)).thenReturn(repo);
        when(repoProjectMapper.selectByIdForUpdate(10L)).thenReturn(repo);
        when(codeSymbolMapper.countByRepoAndCommit(10L, "newcommit333")).thenReturn(0L);
        when(codeSymbolMapper.selectList(any())).thenReturn(List.of());
        when(indexJobMapper.updateStageWithFence(anyString(), eq(1L), anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(1);
        when(indexJobMapper.selectByJobIdForUpdate("job-fail-1")).thenReturn(claimed);
        when(indexJobMapper.markFailedWithFence(eq("job-fail-1"), eq(1L), anyString())).thenReturn(1);
        when(indexJobMapper.countOtherActiveActivatingJobs(10L, "job-fail-1")).thenReturn(0L);

        when(gitRepositoryService.shallowClone(any(), eq("main"), eq("job-fail-1")))
                .thenReturn(new GitRepositoryService.ClonedRepoResult(cloneDir, "main", "newcommit333"));
        doThrow(new BusinessException(503, "未配置硅基流动 SILICONFLOW_API_KEY"))
                .when(embeddingService).embedTexts(anyList(), any());

        pipelineService.executeClaimedJob(claimed);

        verify(retrievalCacheService, never()).bumpIndexVersion(anyLong(), anyString());
        verify(qdrantVectorService, never()).deleteByRepoAndCommit(anyLong(), anyString());
        verify(gitRepositoryService).cleanupCloneDir(cloneDir);
        verify(heartbeatManager).unregister(leaseHandle);

        ArgumentCaptor<IndexJobEvent> eventCaptor = ArgumentCaptor.forClass(IndexJobEvent.class);
        verify(taskEventService, org.mockito.Mockito.atLeastOnce()).publish(eventCaptor.capture());
        IndexJobEvent last = eventCaptor.getAllValues().get(eventCaptor.getAllValues().size() - 1);
        assertThat(last.getStage()).isEqualTo(IndexJobStage.FAILED.name());
        assertThat(last.getMessage()).contains("SILICONFLOW_API_KEY");
    }

    @Test
    void shouldBumpRetrievalCacheVersionAfterForceRebuildCommitAndSurviveVersionBumpFailure(@TempDir Path cloneDir) throws Exception {
        Files.writeString(cloneDir.resolve("README.md"), "# Demo\nForce rebuild same commit\n");

        IndexJob forceRebuildJob = IndexJob.builder()
                .id(105L)
                .jobId("job-force-rebuild-1")
                .repoId(10L)
                .targetRef("main")
                .commitSha("samecommit111")
                .forceRebuild(true)
                .activateVersion(true)
                .stage(IndexJobStage.CLONING.name())
                .workerId("node-1")
                .fenceToken(1L)
                .attemptCount(1)
                .build();
        stubShortTransactions();

        RepoProject repo = RepoProject.builder()
                .id(10L)
                .repoKey("owner/demo")
                .repoUrl("https://github.com/owner/demo")
                .activeCommitSha("samecommit111")
                .activeIndexJobId(80L)
                .status(RepoStatus.READY.name())
                .build();
        when(repoProjectMapper.selectById(10L)).thenReturn(repo);
        when(repoProjectMapper.selectByIdForUpdate(10L)).thenReturn(repo);
        when(codeSymbolMapper.selectList(any())).thenReturn(List.of());
        when(indexJobMapper.updateStageWithFence(anyString(), eq(1L), anyString(), anyString(), anyInt(), anyString()))
                .thenReturn(1);
        when(indexJobMapper.selectByJobIdForUpdate("job-force-rebuild-1")).thenReturn(forceRebuildJob);
        when(indexJobMapper.markCompletedWithFence(eq("job-force-rebuild-1"), eq(1L), eq("samecommit111"), anyString()))
                .thenReturn(1);
        when(gitRepositoryService.shallowClone(any(), eq("main"), eq("job-force-rebuild-1")))
                .thenReturn(new GitRepositoryService.ClonedRepoResult(cloneDir, "main", "samecommit111"));
        when(embeddingService.embedTexts(anyList(), any())).thenReturn(List.of(new float[]{0.3f, 0.4f}));
        // 模拟事务提交后递增缓存版本号时 Redis 异常，验证绝不影响索引任务完成
        doThrow(new RuntimeException("Redis timeout"))
                .when(retrievalCacheService).bumpIndexVersion(10L, "samecommit111");

        pipelineService.executeClaimedJob(forceRebuildJob);

        // 严格校验在终态落库提交（markCompletedWithFence）之后才递增缓存版本号
        InOrder order = inOrder(codeSymbolMapper, indexJobMapper, retrievalCacheService, taskEventService);
        order.verify(codeSymbolMapper).insertBatch(anyList());
        order.verify(indexJobMapper).markCompletedWithFence(eq("job-force-rebuild-1"), eq(1L), eq("samecommit111"), anyString());
        order.verify(retrievalCacheService).bumpIndexVersion(10L, "samecommit111");

        verify(indexJobMapper, never()).markFailedWithFence(anyString(), anyLong(), anyString());
        ArgumentCaptor<IndexJobEvent> eventCaptor = ArgumentCaptor.forClass(IndexJobEvent.class);
        verify(taskEventService, org.mockito.Mockito.atLeastOnce()).publish(eventCaptor.capture());
        IndexJobEvent last = eventCaptor.getAllValues().get(eventCaptor.getAllValues().size() - 1);
        assertThat(last.getStage()).isEqualTo(IndexJobStage.COMPLETED.name());
        assertThat(last.getProgress()).isEqualTo(100);
    }

    @SuppressWarnings("unchecked")
    private void stubShortTransactions() {
        lenient().doAnswer(invocation -> {
            Consumer<TransactionStatus> action = invocation.getArgument(0);
            action.accept(null);
            return null;
        }).when(transactionTemplate).executeWithoutResult(any());
        lenient().when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> cb = invocation.getArgument(0);
            return cb.doInTransaction(null);
        });
    }

    private IndexJob sampleClaimedJob(Long id, String jobId, String commitSha, boolean activateVersion, long fenceToken) {
        return IndexJob.builder()
                .id(id)
                .jobId(jobId)
                .repoId(10L)
                .targetRef("main")
                .commitSha(commitSha)
                .forceRebuild(false)
                .activateVersion(activateVersion)
                .stage(IndexJobStage.CLONING.name())
                .workerId("node-1")
                .fenceToken(fenceToken)
                .attemptCount(1)
                .build();
    }

    private String sha256(String text) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
    }
}

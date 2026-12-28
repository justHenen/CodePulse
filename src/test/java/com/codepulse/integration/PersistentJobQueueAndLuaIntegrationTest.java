package com.codepulse.integration;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.codepulse.dto.SubmitRepoIndexRequest;
import com.codepulse.dto.SubmitRepoIndexResponse;
import com.codepulse.entity.CodeSymbol;
import com.codepulse.entity.IndexJob;
import com.codepulse.entity.PrReviewRecord;
import com.codepulse.entity.RepoProject;
import com.codepulse.enums.IndexJobStage;
import com.codepulse.enums.RepoStatus;
import com.codepulse.mapper.CodeSymbolMapper;
import com.codepulse.mapper.IndexJobMapper;
import com.codepulse.mapper.PrReviewRecordMapper;
import com.codepulse.mapper.RepoProjectMapper;
import com.codepulse.service.auth.AuthContext;
import com.codepulse.service.auth.AuthPrincipal;
import com.codepulse.service.git.GitRepositoryService;
import com.codepulse.service.index.RepoIndexAppService;
import com.codepulse.service.index.RepoIndexPipelineService;
import com.codepulse.service.queue.PersistentJobQueueService;
import com.codepulse.service.recovery.StaleJobRecoveryScheduler;
import com.codepulse.service.review.GitHubPrClient;
import com.codepulse.service.review.PrContextEnricher;
import com.codepulse.service.review.UnifiedDiffParser;
import com.codepulse.service.security.RateLimitAndQuotaService;
import com.codepulse.service.security.RedisMutexLock;
import com.codepulse.service.vector.EmbeddingService;
import com.codepulse.service.vector.QdrantVectorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * 真实 MySQL 8（Flyway V1-V7 + InnoDB SKIP LOCKED / READ COMMITTED / Fencing Token CAS）与真实 Redis 7（Lua 脚本）集成测试。
 * <p>
 * 运行方式（启动 {@code docker compose --env-file .env up -d --wait} 后执行）：
 * {@code mvn test -Dtest=PersistentJobQueueAndLuaIntegrationTest -Dcodepulse.run.it=true}
 */
@SpringBootTest(properties = {
        "codepulse.queue.enabled=false",
        "codepulse.recovery.enabled=false",
        "codepulse.rate-limit.enabled=true"
})
@EnabledIfSystemProperty(named = "codepulse.run.it", matches = "true")
class PersistentJobQueueAndLuaIntegrationTest {

    private static final String IT_REPO_PREFIX = "it-queue/";

    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private RepoProjectMapper repoProjectMapper;
    @Autowired
    private IndexJobMapper indexJobMapper;
    @Autowired
    private CodeSymbolMapper codeSymbolMapper;
    @Autowired
    private PrReviewRecordMapper prReviewRecordMapper;
    @Autowired
    private PersistentJobQueueService jobQueueService;
    @Autowired
    private RepoIndexPipelineService pipelineService;
    @Autowired
    private RepoIndexAppService repoIndexAppService;
    @Autowired
    private PrContextEnricher prContextEnricher;
    @Autowired
    private StaleJobRecoveryScheduler recoveryScheduler;
    @Autowired
    private RateLimitAndQuotaService rateLimitAndQuotaService;
    @Autowired
    private RedisMutexLock redisMutexLock;
    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @MockitoBean
    private GitRepositoryService gitRepositoryService;
    @MockitoBean
    private EmbeddingService embeddingService;
    @MockitoBean
    private QdrantVectorService qdrantVectorService;

    @AfterEach
    void cleanUpTestData() {
        AuthContext.clear();
        List<RepoProject> testRepos = repoProjectMapper.selectList(new LambdaQueryWrapper<RepoProject>()
                .likeRight(RepoProject::getRepoKey, IT_REPO_PREFIX));
        for (RepoProject repo : testRepos) {
            codeSymbolMapper.delete(new LambdaQueryWrapper<CodeSymbol>().eq(CodeSymbol::getRepoId, repo.getId()));
            indexJobMapper.delete(new LambdaQueryWrapper<IndexJob>().eq(IndexJob::getRepoId, repo.getId()));
            repoProjectMapper.deleteById(repo.getId());
        }
        prReviewRecordMapper.delete(new LambdaQueryWrapper<PrReviewRecord>()
                .likeRight(PrReviewRecord::getRepoKey, IT_REPO_PREFIX));
    }

    @Test
    void shouldUseClaimIndexWithoutFilesortAndClaimConcurrentlyWithSkipLocked() throws Exception {
        RepoProject r1 = insertTestRepo("skip-a", "", 0L, RepoStatus.PENDING);
        RepoProject r2 = insertTestRepo("skip-b", "", 0L, RepoStatus.PENDING);
        IndexJob j1 = insertQueuedIndexJobSecondsAgo(r1.getId(), "sha-a1", true, 10);
        IndexJob j2 = insertQueuedIndexJobSecondsAgo(r2.getId(), "sha-b1", true, 5);

        // 1. 验证 EXPLAIN 命中 idx_cp_index_job_claim 且绝无 Using filesort
        List<Map<String, Object>> plan = jdbcTemplate.queryForList("""
                EXPLAIN SELECT id, job_id FROM cp_index_job
                WHERE stage = 'QUEUED' AND queued_at <= NOW() AND attempt_count < 2
                ORDER BY queued_at ASC, id ASC
                LIMIT 1
                FOR UPDATE SKIP LOCKED
                """);
        assertThat(plan).isNotEmpty();
        String chosenKey = String.valueOf(plan.get(0).get("key"));
        String extra = String.valueOf(plan.get(0).get("Extra"));
        assertThat(chosenKey).isEqualTo("idx_cp_index_job_claim");
        assertThat(extra).doesNotContainIgnoringCase("Using filesort");

        // 2. 双线程并发 SKIP LOCKED 抢占互不重叠、不阻塞
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Optional<IndexJob>> task = () -> jobQueueService.claimNextIndexJob();
            Future<Optional<IndexJob>> f1 = pool.submit(task);
            Future<Optional<IndexJob>> f2 = pool.submit(task);
            Optional<IndexJob> c1 = f1.get();
            Optional<IndexJob> c2 = f2.get();

            assertThat(c1).isPresent();
            assertThat(c2).isPresent();
            assertThat(Set.of(c1.get().getJobId(), c2.get().getJobId()))
                    .containsExactlyInAnyOrder(j1.getJobId(), j2.getJobId());
            assertThat(c1.get().getFenceToken()).isEqualTo(1L);
            assertThat(c2.get().getFenceToken()).isEqualTo(1L);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void shouldDeferSameCommitConflictWithoutBlockingOtherReposOrConsumingAttemptCount() {
        RepoProject repoA = insertTestRepo("conflict-a", "", 0L, RepoStatus.INDEXING);
        RepoProject repoB = insertTestRepo("conflict-b", "", 0L, RepoStatus.PENDING);

        // repoA 同 commit 已有活跃租约任务（严格按 MySQL NOW() 设置未来租约）
        IndexJob runningA = insertRunningIndexJob(repoA.getId(), "sha-same", true, "other-worker", 1L, 1, 60);

        // repoA 排在队头的冲突 QUEUED 任务，后面跟着 repoB 的正常 QUEUED 任务
        IndexJob queuedConflictA = insertQueuedIndexJobSecondsAgo(repoA.getId(), "sha-same", true, 20);
        IndexJob queuedB = insertQueuedIndexJobSecondsAgo(repoB.getId(), "sha-b", true, 10);

        Optional<IndexJob> claimed = jobQueueService.claimNextIndexJob();

        assertThat(claimed).isPresent();
        assertThat(claimed.get().getJobId()).isEqualTo(queuedB.getJobId());

        // 验证冲突任务已退避延后（MySQL 服务端判定 queued_at > NOW()）且不消耗 attempt_count
        IndexJob deferredA = indexJobMapper.selectById(queuedConflictA.getId());
        assertThat(deferredA.getStage()).isEqualTo(IndexJobStage.QUEUED.name());
        assertThat(deferredA.getAttemptCount()).isEqualTo(0);
        Integer isDeferred = jdbcTemplate.queryForObject(
                "SELECT CASE WHEN queued_at > NOW() THEN 1 ELSE 0 END FROM cp_index_job WHERE id = ?",
                Integer.class, queuedConflictA.getId());
        assertThat(isDeferred).isEqualTo(1);
    }

    /**
     * 集成测试 ①：主动提交复用进行中的 activate_version=0 任务，原子升级为 1，终态从库重读并成功切换生效版本。
     */
    @Test
    void shouldUpgradeInFlightNonActivatingJobAndSwitchActiveVersionOnCompletion(@TempDir Path cloneDir) throws Exception {
        prepareSampleJavaRepo(cloneDir, "UpgradedService", "executeUpgrade");
        RepoProject repo = insertTestRepo("upgrade-0to1", "sha-old-c1", 1L, RepoStatus.READY);

        // 模拟 PR 冷启动已创建并认领的 activate_version=0 任务（正在执行中）
        IndexJob auxInFlight = insertRunningIndexJob(repo.getId(), "sha-new-c2", false, "w-pr", 1L, 1, 60);

        // 主动提交同仓库同 Commit C2，命中复用并原子将 activate_version 升级为 1
        String quotaDate = "20261227";
        long testUserId = 90001L;
        AuthContext.set(new AuthPrincipal(testUserId, "it-user", "IT", "USER", "LOCAL_PASSWORD"));
        AuthContext.setQuotaDate(quotaDate);
        when(gitRepositoryService.resolveRemoteHead(any(), anyString()))
                .thenReturn(new GitRepositoryService.RemoteHeadInfo("main", "sha-new-c2"));

        SubmitRepoIndexRequest req = new SubmitRepoIndexRequest();
        req.setRepoUrl(repo.getRepoUrl());
        SubmitRepoIndexResponse resp = repoIndexAppService.submitIndexJob(req);

        assertThat(resp.getJobId()).isEqualTo(auxInFlight.getJobId());
        assertThat(indexJobMapper.selectById(auxInFlight.getId()).getActivateVersion()).isTrue();

        // Worker 仍拿着最初内存快照（activateVersion=false）跑完管道，终态短事务从库重读后应切换生效版本至 C2
        when(gitRepositoryService.shallowClone(any(), eq("main"), eq(auxInFlight.getJobId())))
                .thenReturn(new GitRepositoryService.ClonedRepoResult(cloneDir, "main", "sha-new-c2"));
        when(embeddingService.embedTexts(anyList(), any()))
                .thenAnswer(inv -> ((List<?>) inv.getArgument(0)).stream().map(x -> new float[]{0.1f, 0.2f}).toList());

        pipelineService.executeClaimedJob(auxInFlight);

        RepoProject afterRepo = repoProjectMapper.selectById(repo.getId());
        assertThat(afterRepo.getActiveCommitSha()).isEqualTo("sha-new-c2");
        assertThat(afterRepo.getActiveIndexJobId()).isEqualTo(auxInFlight.getId());
        assertThat(afterRepo.getStatus()).isEqualTo(RepoStatus.READY.name());
        assertThat(codeSymbolMapper.countByRepoAndCommit(repo.getId(), "sha-new-c2")).isGreaterThan(0L);
    }

    /**
     * 集成测试 ②（场景 A）：当前生效版本较新（C2）时，PR 审查一个较旧未建索引的 base commit（C1），
     * 验证 activate_version=0 全程不改仓库状态、不回退 C2，且 PR 能精确读取 C1 符号上下文。
     */
    @Test
    void shouldIndexOlderPrBaseCommitWithoutTouchingNewerActiveRepoVersionOrStatus(@TempDir Path cloneDir) throws Exception {
        prepareSampleJavaRepo(cloneDir, "LegacyOrderService", "legacySubmit");
        RepoProject repo = insertTestRepo("pr-older-base", "sha-newer-c2", 500L, RepoStatus.READY);

        when(gitRepositoryService.shallowClone(any(), eq("main"), anyString()))
                .thenAnswer(inv -> {
                    // 克隆执行期间校验仓库状态全程保持 READY，绝不被 activate_version=0 改成 INDEXING
                    RepoProject during = repoProjectMapper.selectById(repo.getId());
                    assertThat(during.getStatus()).isEqualTo(RepoStatus.READY.name());
                    assertThat(during.getActiveCommitSha()).isEqualTo("sha-newer-c2");
                    return new GitRepositoryService.ClonedRepoResult(cloneDir, "main", "sha-older-c1");
                });
        when(embeddingService.embedTexts(anyList(), any()))
                .thenAnswer(inv -> ((List<?>) inv.getArgument(0)).stream().map(x -> new float[]{0.3f, 0.4f}).toList());

        RepoIndexPipelineService.EnsuredIndexResult ensured = pipelineService.ensureRepositoryIndexed(
                repo.getRepoUrl(), repo.getRepoKey(), "main", "sha-older-c1");

        assertThat(ensured.indexedCommitSha()).isEqualTo("sha-older-c1");
        assertThat(codeSymbolMapper.countByRepoAndCommit(repo.getId(), "sha-older-c1")).isGreaterThan(0L);

        // 仓库生效指针仍稳守 C2，且状态全程为 READY
        RepoProject afterRepo = repoProjectMapper.selectById(repo.getId());
        assertThat(afterRepo.getActiveCommitSha()).isEqualTo("sha-newer-c2");
        assertThat(afterRepo.getActiveIndexJobId()).isEqualTo(500L);
        assertThat(afterRepo.getStatus()).isEqualTo(RepoStatus.READY.name());

        // PR 上下文增强器按显式 targetCommitSha=sha-older-c1 成功检索到 C1 符号
        GitHubPrClient.GitHubPrFile file = new GitHubPrClient.GitHubPrFile(
                "src/main/java/com/demo/LegacyOrderService.java", null, "modified", 1, 0, 1,
                "@@ -2,3 +2,4 @@\n public class LegacyOrderService {\n+    // change\n");
        GitHubPrClient.GitHubPrData prData = new GitHubPrClient.GitHubPrData(
                "it-queue", "pr-older-base", repo.getRepoKey(), 12, "https://github.com/" + repo.getRepoKey() + "/pull/12",
                "fix legacy", "", "open", "dev", "main", "fix", "sha-older-c1", "sha-head-x", 1, 0, 1, false, List.of(file));
        List<UnifiedDiffParser.ParsedDiffFile> diffFiles = new UnifiedDiffParser().parseFiles(List.of(file));

        PrContextEnricher.EnrichedPrContext enriched = prContextEnricher.enrich(prData, diffFiles, afterRepo, "sha-older-c1");
        assertThat(enriched.contextMode()).isEqualTo("CONTEXT_ENHANCED");
        assertThat(enriched.indexedCommitSha()).isEqualTo("sha-older-c1");
        assertThat(enriched.items()).isNotEmpty();
    }

    /**
     * 集成测试 ②（场景 B）：版本较旧的 activate_version=1 任务跳过生效切换时，必须正确恢复仓库状态不卡在 INDEXING。
     */
    @Test
    void shouldRestoreRepoStatusWhenOlderActivatingJobSkipsSwitch(@TempDir Path cloneDir) throws Exception {
        prepareSampleJavaRepo(cloneDir, "OldBranchService", "oldAction");
        RepoProject repo = insertTestRepo("older-skip-restore", "sha-newer-c2", 0L, RepoStatus.READY);

        // 先插旧任务（ID 较小），再插新任务（ID 较大）并让新任务先完成生效
        IndexJob olderJob = insertQueuedIndexJobSecondsAgo(repo.getId(), "sha-older-c1", true, 20);
        IndexJob newerJob = insertQueuedIndexJobSecondsAgo(repo.getId(), "sha-newer-c2", true, 10);
        assertThat(newerJob.getId()).isGreaterThan(olderJob.getId());

        // 模拟新任务已完成并写入 active_index_job_id = newerJob.id，随后旧任务开始执行并把状态设为 INDEXING
        jdbcTemplate.update(
                "UPDATE cp_repo_project SET active_commit_sha = ?, active_index_job_id = ?, status = 'INDEXING' WHERE id = ?",
                "sha-newer-c2", newerJob.getId(), repo.getId());
        indexJobMapper.markClaimed(olderJob.getId(), "w-old", 60, "claimed older");
        IndexJob claimedOlder = indexJobMapper.selectById(olderJob.getId());

        when(gitRepositoryService.shallowClone(any(), eq("main"), eq(claimedOlder.getJobId())))
                .thenReturn(new GitRepositoryService.ClonedRepoResult(cloneDir, "main", "sha-older-c1"));
        when(embeddingService.embedTexts(anyList(), any()))
                .thenAnswer(inv -> ((List<?>) inv.getArgument(0)).stream().map(x -> new float[]{0.5f, 0.6f}).toList());

        pipelineService.executeClaimedJob(claimedOlder);

        // 断言：旧 Commit 不覆盖 C2，但仓库状态已正确从 INDEXING 恢复为 READY
        RepoProject afterRepo = repoProjectMapper.selectById(repo.getId());
        assertThat(afterRepo.getActiveCommitSha()).isEqualTo("sha-newer-c2");
        assertThat(afterRepo.getActiveIndexJobId()).isEqualTo(newerJob.getId());
        assertThat(afterRepo.getStatus()).isEqualTo(RepoStatus.READY.name());

        IndexJob finishedOlder = indexJobMapper.selectById(olderJob.getId());
        assertThat(finishedOlder.getStage()).isEqualTo(IndexJobStage.COMPLETED.name());
        assertThat(finishedOlder.getMessage()).contains("跳过生效版本切换");
    }

    @Test
    void shouldRecoverExpiredLeaseRequeueThenFailOnExhaustedAndPreserveAttemptOnShutdown() {
        RepoProject repo = insertTestRepo("recovery-lease", "sha-base", 1L, RepoStatus.INDEXING);

        // 1. 租约过期（按 MySQL NOW() 提前 15 秒过期）且 attempt_count=1 (< maxAttempts=2) -> 自动重入队，刷新 queued_at 且 fence_token 自增
        IndexJob expiredRetryable = insertRunningIndexJob(repo.getId(), "sha-r1", true, "dead-node", 1L, 1, -15);
        jdbcTemplate.update("UPDATE cp_index_job SET queued_at = DATE_SUB(NOW(), INTERVAL 30 MINUTE) WHERE id = ?", expiredRetryable.getId());

        int count = recoveryScheduler.recoverStaleIndexJobs();
        assertThat(count).isGreaterThanOrEqualTo(1);

        IndexJob requeued = indexJobMapper.selectById(expiredRetryable.getId());
        assertThat(requeued.getStage()).isEqualTo(IndexJobStage.QUEUED.name());
        assertThat(requeued.getFenceToken()).isEqualTo(2L);
        Integer queuedFresh = jdbcTemplate.queryForObject(
                "SELECT CASE WHEN queued_at > DATE_SUB(NOW(), INTERVAL 1 MINUTE) THEN 1 ELSE 0 END FROM cp_index_job WHERE id = ?",
                Integer.class, requeued.getId());
        assertThat(queuedFresh).isEqualTo(1);

        // 2. 模拟僵尸 Worker 持旧 fence_token=1 写终态 CAS 必须返回 0
        int staleWrite = indexJobMapper.markCompletedWithFence(requeued.getJobId(), 1L, "sha-r1", "zombie");
        assertThat(staleWrite).isEqualTo(0);

        // 3. 优雅停机无损回队：先认领（attempt=2, fence=3），停机回队后 attempt 回到 1 且状态回到 QUEUED
        indexJobMapper.markClaimed(requeued.getId(), "shutting-node", 60, "claimed");
        int shutRows = indexJobMapper.requeueOnShutdownWithFence(requeued.getJobId(), "shutting-node", 3L, "shutdown");
        assertThat(shutRows).isEqualTo(1);
        IndexJob afterShut = indexJobMapper.selectById(requeued.getId());
        assertThat(afterShut.getStage()).isEqualTo(IndexJobStage.QUEUED.name());
        assertThat(afterShut.getAttemptCount()).isEqualTo(1);
        assertThat(afterShut.getFenceToken()).isEqualTo(4L);
    }

    @Test
    void shouldExecuteRealRedisLuaSlidingWindowQuotaRefundAndMutexLock() throws Exception {
        long uid = 987654L;
        String ip = "198.51.100." + (Math.abs(UUID.randomUUID().hashCode()) % 200 + 1);
        String rlKey = "codepulse:rl:register:ip:" + ip;
        String oldDay = "20261225";
        String userOldDayKey = "codepulse:quota:ai:user:" + uid + ":" + oldDay;
        String globalOldDayKey = "codepulse:quota:ai:global:" + oldDay;
        String mutexKey = "codepulse:lock:it-mutex:" + shortUuid();

        try {
            // 1. 验证真实 Redis TIME + ZSET 精确滑动窗口（默认每小时 5 次，第 6 次必拦截且同毫秒并发不覆盖）
            for (int i = 0; i < 5; i++) {
                rateLimitAndQuotaService.checkRegisterRateLimit(ip);
            }
            assertThatThrownBy(() -> rateLimitAndQuotaService.checkRegisterRateLimit(ip))
                    .isInstanceOf(com.codepulse.exception.BusinessException.class)
                    .extracting("code")
                    .isEqualTo(429);
            assertThat(stringRedisTemplate.opsForZSet().zCard(rlKey)).isEqualTo(5L);

            // 2. 验证跨日按 quotaDate 精准退额（只扣减原日期，永不退成负数）
            stringRedisTemplate.opsForValue().set(userOldDayKey, "2", Duration.ofMinutes(5));
            stringRedisTemplate.opsForValue().set(globalOldDayKey, "5", Duration.ofMinutes(5));
            rateLimitAndQuotaService.refundDailyAiQuota(uid, oldDay);
            assertThat(stringRedisTemplate.opsForValue().get(userOldDayKey)).isEqualTo("1");
            assertThat(stringRedisTemplate.opsForValue().get(globalOldDayKey)).isEqualTo("4");

            // 3. 验证轻量 RedisMutexLock 互斥与令牌校验防误删
            RedisMutexLock.LockHandle h1 = redisMutexLock.tryLock(mutexKey, Duration.ofMillis(50), Duration.ofSeconds(10));
            assertThat(h1).isNotNull();
            RedisMutexLock.LockHandle h2 = redisMutexLock.tryLock(mutexKey, Duration.ofMillis(80), Duration.ofSeconds(10));
            assertThat(h2).isNull();
            // 伪造错误 token 无法删除他人锁
            redisMutexLock.unlock(new RedisMutexLock.LockHandle(mutexKey, "wrong-token"));
            assertThat(stringRedisTemplate.opsForValue().get(mutexKey)).isEqualTo(h1.token());
            redisMutexLock.unlock(h1);
            assertThat(stringRedisTemplate.opsForValue().get(mutexKey)).isNull();
        } finally {
            stringRedisTemplate.delete(List.of(rlKey, userOldDayKey, globalOldDayKey, mutexKey));
        }
    }

    private RepoProject insertTestRepo(String suffix, String activeCommit, Long activeJobId, RepoStatus status) {
        String key = IT_REPO_PREFIX + suffix + "-" + shortUuid();
        RepoProject repo = RepoProject.builder()
                .repoKey(key)
                .repoUrl("https://github.com/" + key)
                .defaultBranch("main")
                .activeCommitSha(activeCommit)
                .activeIndexJobId(activeJobId)
                .snapshotObject("")
                .indexedFileCount(0)
                .indexedChunkCount(0)
                .status(status.name())
                .lastError("")
                .build();
        repoProjectMapper.insert(repo);
        return repo;
    }

    private IndexJob insertQueuedIndexJobSecondsAgo(Long repoId, String commitSha, boolean activateVersion, int secondsAgo) {
        IndexJob job = IndexJob.builder()
                .jobId("job-it-" + shortUuid())
                .repoId(repoId)
                .targetRef("main")
                .commitSha(commitSha)
                .forceRebuild(false)
                .activateVersion(activateVersion)
                .stage(IndexJobStage.QUEUED.name())
                .progress(5)
                .message("queued")
                .workerId("")
                .fenceToken(0L)
                .attemptCount(0)
                .build();
        indexJobMapper.insert(job);
        jdbcTemplate.update("UPDATE cp_index_job SET queued_at = DATE_SUB(NOW(), INTERVAL ? SECOND) WHERE id = ?",
                secondsAgo, job.getId());
        return indexJobMapper.selectById(job.getId());
    }

    private IndexJob insertRunningIndexJob(Long repoId,
                                           String commitSha,
                                           boolean activateVersion,
                                           String workerId,
                                           long fenceToken,
                                           int attemptCount,
                                           int leaseOffsetSeconds) {
        IndexJob job = IndexJob.builder()
                .jobId("job-it-run-" + shortUuid())
                .repoId(repoId)
                .targetRef("main")
                .commitSha(commitSha)
                .forceRebuild(false)
                .activateVersion(activateVersion)
                .stage(IndexJobStage.CLONING.name())
                .progress(15)
                .message("running")
                .workerId(workerId)
                .fenceToken(fenceToken)
                .attemptCount(attemptCount)
                .build();
        indexJobMapper.insert(job);
        jdbcTemplate.update(
                "UPDATE cp_index_job SET queued_at = DATE_SUB(NOW(), INTERVAL 5 SECOND), lease_until = DATE_ADD(NOW(), INTERVAL ? SECOND) WHERE id = ?",
                leaseOffsetSeconds, job.getId());
        return indexJobMapper.selectById(job.getId());
    }

    private void prepareSampleJavaRepo(Path dir, String className, String methodName) throws Exception {
        Files.createDirectories(dir.resolve("src/main/java/com/demo"));
        Files.writeString(dir.resolve("src/main/java/com/demo/" + className + ".java"), """
                package com.demo;
                public class %s {
                    public String %s() {
                        return "ok";
                    }
                }
                """.formatted(className, methodName));
    }

    private String shortUuid() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }
}

package com.codepulse.service.index;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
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
import com.codepulse.service.git.CodeHostingProvider;
import com.codepulse.service.git.CodeHostingProviderRegistry;
import com.codepulse.service.git.GitRepositoryService;
import com.codepulse.service.parser.ParsedCodeChunk;
import com.codepulse.service.parser.RepositoryCodeParser;
import com.codepulse.service.queue.JobLeaseHeartbeatManager;
import com.codepulse.service.queue.PersistentJobQueueService;
import com.codepulse.service.queue.StaleFenceTokenException;
import com.codepulse.service.retrieval.RetrievalCacheService;
import com.codepulse.service.vector.CodeVectorPoint;
import com.codepulse.service.vector.EmbeddingService;
import com.codepulse.service.vector.QdrantVectorService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 仓库异步 AST 索引核心编排管道（基于 MySQL 租约队列 + Fencing Token CAS + 版本解耦切换）。
 * <p>
 * 严格遵循以下工程与并发一致性红线：
 * <ul>
 *     <li>通过 {@link JobLeaseHeartbeatManager} 执行心跳续约与硬超时确定性收口，所有阶段推进与终态写入强制校验 {@code fence_token} CAS；</li>
 *     <li>严格区分「构建指定 Commit 索引（{@code activate_version = 0}）」与「切换仓库生效版本（{@code activate_version = 1}）」：
 *         {@code activate_version = 0} 全程不修改 {@code cp_repo_project} 状态；终态短事务内加锁重读 {@code activate_version}，
 *         确保中途被主动提交升级为 1 的任务能正确切指针；版本较旧（{@code active_index_job_id > job.id}）跳过切换时自动恢复仓库状态；</li>
 *     <li>任务失败、超时或跳过切换分支一律不删 Qdrant 向量，彻底消除与接管者及在途 PR 审查的删除竞态。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RepoIndexPipelineService {

    private static final int SYMBOL_INSERT_BATCH_SIZE = 200;
    private static final long WAIT_POLL_INTERVAL_MS = 2_000L;

    private final PersistentJobQueueService jobQueueService;
    private final JobLeaseHeartbeatManager heartbeatManager;
    private final TransactionTemplate transactionTemplate;
    private final RepoProjectMapper repoProjectMapper;
    private final IndexJobMapper indexJobMapper;
    private final CodeSymbolMapper codeSymbolMapper;
    private final CodeHostingProviderRegistry hostingProviderRegistry;
    private final RepositoryCodeParser repositoryCodeParser;
    private final EmbeddingService embeddingService;
    private final QdrantVectorService qdrantVectorService;
    private final RetrievalCacheService retrievalCacheService;
    private final TaskEventService taskEventService;
    private final AiProperties aiProperties;
    private final CodePulseProperties codePulseProperties;
    private final ObjectMapper objectMapper;

    /**
     * 确保指定仓库在目标 Commit 下已具备可用的 AST 符号与 Qdrant 向量索引（供 PR 异步审查按需串联调用）。
     * <p>
     * 关键并发保障：
     * <ul>
     *     <li>先按 {@code repoId + commitSha} 检查指定 Commit 是否已有符号数据，无需覆盖仓库较新的 {@code activeCommitSha}；</li>
     *     <li>若存在同 Commit 的 {@code QUEUED} 任务：不锁仓库，通过单行 CAS 直接认领，杜绝与抢占线程的反向锁死锁；</li>
     *     <li>若存在同 Commit 运行中任务：不持任何锁/事务，在外部有界轮询等待完成；</li>
     *     <li>若需新建辅助索引任务：仓库已有生效版本时置 {@code activate_version = 0}（全程不改仓库状态与生效指针），首次冷启动置 {@code 1}。</li>
     * </ul>
     */
    public EnsuredIndexResult ensureRepositoryIndexed(String repoUrl,
                                                      String repoKey,
                                                      String targetBranch,
                                                      String targetCommitSha) {
        CodeHostingProviderRegistry.ResolvedRepo resolved = hostingProviderRegistry.resolveForRepoUrl(repoUrl);
        CodeHostingProvider provider = resolved.provider();
        CodeHostingProvider.ParsedRepoRef parsed = resolved.repo();
        String validRef = provider.validateOptionalRef(targetBranch);

        String resolvedCommit = targetCommitSha == null ? "" : targetCommitSha.trim();
        String resolvedBranch = validRef;
        if (resolvedCommit.isBlank()) {
            GitRepositoryService.RemoteHeadInfo head = provider.resolveRemoteHead(parsed, validRef);
            resolvedCommit = head.commitSha();
            resolvedBranch = head.resolvedBranch();
        }
        final String finalCommit = resolvedCommit;
        final String finalBranch = (resolvedBranch == null || resolvedBranch.isBlank()) ? "main" : resolvedBranch;

        // 1. 确保仓库主记录存在（无外层锁，唯一键冲突时幂等重查）
        RepoProject repo = ensureRepoProjectExists(parsed, finalBranch);

        // 2. 指定 Commit 若已就绪（生效指针匹配 或 符号表已有该 Commit 数据），直接返回
        if (isCommitIndexed(repo, finalCommit)) {
            return new EnsuredIndexResult(repo, finalCommit);
        }

        // 3. 若存在同 Commit 的 QUEUED 任务，不持仓库锁直接单行 CAS 认领（杜绝与抢占锁序交叉死锁）
        IndexJob queued = indexJobMapper.selectOne(new LambdaQueryWrapper<IndexJob>()
                .eq(IndexJob::getRepoId, repo.getId())
                .eq(IndexJob::getCommitSha, finalCommit)
                .eq(IndexJob::getStage, IndexJobStage.QUEUED.name())
                .orderByAsc(IndexJob::getId)
                .last("LIMIT 1"));
        if (queued != null && queued.getId() != null) {
            Optional<IndexJob> claimed = jobQueueService.tryClaimQueuedIndexJobById(queued.getId());
            if (claimed.isPresent()) {
                executeClaimedJob(claimed.get());
                RepoProject updatedRepo = repoProjectMapper.selectById(repo.getId());
                return new EnsuredIndexResult(updatedRepo != null ? updatedRepo : repo, finalCommit);
            }
        }

        // 4. 若已有同 Commit 的活跃运行中任务，在无事务/无锁状态下有界轮询等待其完成
        IndexJob running = findActiveRunningJob(repo.getId(), finalCommit);
        if (running != null) {
            waitForInFlightJobOutsideTransaction(running.getJobId());
            RepoProject refreshed = repoProjectMapper.selectById(repo.getId());
            if (isCommitIndexed(refreshed != null ? refreshed : repo, finalCommit)) {
                return new EnsuredIndexResult(refreshed != null ? refreshed : repo, finalCommit);
            }
        }

        // 5. 无排队且无活跃任务：短事务锁仓库复核后插入一条全新预认领任务行（不锁已有任务行，零死锁）
        final Long repoId = repo.getId();
        final String workerId = jobQueueService.getWorkerId();
        final int leaseSeconds = Math.max(15, codePulseProperties.getQueue().getLeaseSeconds());

        PreClaimDecision decision = transactionTemplate.execute(status -> {
            RepoProject lockedRepo = repoProjectMapper.selectByIdForUpdate(repoId);
            if (lockedRepo == null) {
                throw new BusinessException(404, "关联仓库元数据不存在: repoId=" + repoId);
            }
            if (isCommitIndexed(lockedRepo, finalCommit)) {
                return PreClaimDecision.alreadyReady(lockedRepo);
            }
            IndexJob active = findActiveRunningJob(repoId, finalCommit);
            if (active != null) {
                return PreClaimDecision.waitExisting(active.getJobId());
            }
            // 仓库已有生效版本时仅构建该 Commit 辅助索引（activate_version=0），首次冷启动则设为 1
            boolean shouldActivate = lockedRepo.getActiveCommitSha() == null || lockedRepo.getActiveCommitSha().isBlank();
            String jobId = "job-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            IndexJob preClaimed = IndexJob.builder()
                    .jobId(jobId)
                    .repoId(repoId)
                    .targetRef(finalBranch)
                    .commitSha(finalCommit)
                    .forceRebuild(false)
                    .activateVersion(shouldActivate)
                    .submitterUserId(null)
                    .quotaDate("")
                    .stage(IndexJobStage.CLONING.name())
                    .progress(10)
                    .message("PR 审查自动触发指定 Commit AST 索引...")
                    .workerId(workerId)
                    .fenceToken(1L)
                    .attemptCount(1)
                    .build();
            indexJobMapper.insertPreClaimed(preClaimed, leaseSeconds);
            return PreClaimDecision.claimed(preClaimed);
        });

        if (decision == null) {
            throw new BusinessException(500, "创建 PR 自动索引任务失败");
        }
        if (decision.alreadyReady()) {
            return new EnsuredIndexResult(decision.repo(), finalCommit);
        }
        if (decision.waitJobId() != null) {
            waitForInFlightJobOutsideTransaction(decision.waitJobId());
            RepoProject refreshed = repoProjectMapper.selectById(repoId);
            return new EnsuredIndexResult(refreshed != null ? refreshed : repo, finalCommit);
        }

        executeClaimedJob(decision.claimedJob());
        RepoProject latestRepo = repoProjectMapper.selectById(repoId);
        return new EnsuredIndexResult(latestRepo != null ? latestRepo : repo, finalCommit);
    }

    /**
     * 执行已被抢占（持有 {@code workerId + fenceToken + leaseUntil}）的仓库异步索引任务。
     *
     * @param claimedJob 已认领的任务快照
     */
    public void executeClaimedJob(IndexJob claimedJob) {
        if (claimedJob == null || claimedJob.getJobId() == null || claimedJob.getJobId().isBlank()) {
            log.warn("忽略缺少 jobId 的非法索引任务");
            return;
        }
        String jobId = claimedJob.getJobId();
        long fenceToken = claimedJob.getFenceToken() == null ? 0L : claimedJob.getFenceToken();
        String workerId = (claimedJob.getWorkerId() == null || claimedJob.getWorkerId().isBlank())
                ? jobQueueService.getWorkerId()
                : claimedJob.getWorkerId();

        RepoProject repo = claimedJob.getRepoId() != null ? repoProjectMapper.selectById(claimedJob.getRepoId()) : null;
        if (repo == null) {
            markFailedWithCas(jobId, fenceToken, claimedJob.getRepoId(), "", claimedJob.getCommitSha(),
                    "关联仓库元数据不存在");
            return;
        }

        JobLeaseHeartbeatManager.LeaseHandle leaseHandle = heartbeatManager.registerIndexLease(
                jobId, repo.getId(), repo.getRepoKey(), claimedJob.getCommitSha(), workerId, fenceToken, Thread.currentThread());
        try {
            executePipeline(claimedJob, repo, fenceToken, leaseHandle);
        } finally {
            heartbeatManager.unregister(leaseHandle);
        }
    }

    /**
     * 执行完整索引状态机（无外层长事务，每阶段状态变更独立短事务并强制携带 {@code fence_token} CAS）。
     */
    void executePipeline(IndexJob claimedJob,
                         RepoProject repo,
                         long fenceToken,
                         JobLeaseHeartbeatManager.LeaseHandle leaseHandle) {
        String jobId = claimedJob.getJobId();
        boolean forceRebuild = Boolean.TRUE.equals(claimedJob.getForceRebuild());
        boolean initialActivateVersion = claimedJob.getActivateVersion() == null || claimedJob.getActivateVersion();
        String oldCommitSha = repo.getActiveCommitSha() == null ? "" : repo.getActiveCommitSha().trim();
        String currentCommitSha = claimedJob.getCommitSha() == null ? "" : claimedJob.getCommitSha().trim();

        // 消费端二次幂等防重：若目标 Commit 已有可用索引且非强制重建，直接复核并结束当前任务
        if (!forceRebuild && !currentCommitSha.isBlank() && isCommitIndexed(repo, currentCommitSha)) {
            boolean switched = completeByReusingExistingCommit(claimedJob, repo, currentCommitSha, fenceToken);
            if (switched) {
                String reuseMsg = "目标 Commit(" + shortSha(currentCommitSha) + ") 索引已就绪，本次幂等复用";
                publishProgress(jobId, repo.getId(), repo.getRepoKey(), currentCommitSha,
                        IndexJobStage.COMPLETED, 100, reuseMsg, repo.getIndexedFileCount(), repo.getIndexedChunkCount());
            }
            return;
        }

        Path clonedDir = null;
        CodeHostingProvider activeProvider = null;

        try {
            leaseHandle.ensureHealthyOrThrow();

            // 二次防线：在消费端同样通过托管平台注册表与白名单做防 SSRF 校验
            CodeHostingProviderRegistry.ResolvedRepo resolved = hostingProviderRegistry.resolveForRepoUrl(repo.getRepoUrl());
            activeProvider = resolved.provider();
            CodeHostingProvider.ParsedRepoRef parsedRepo = resolved.repo();
            String validRef = activeProvider.validateOptionalRef(claimedJob.getTargetRef());

            // 1. 阶段一：浅克隆（activate_version=0 全程不改 cp_repo_project 状态）
            updateJobAndRepoStarting(jobId, fenceToken, repo.getId(), initialActivateVersion, IndexJobStage.CLONING, 15,
                    "正在通过托管平台客户端浅克隆远程仓库...");
            publishProgress(jobId, repo.getId(), repo.getRepoKey(), currentCommitSha,
                    IndexJobStage.CLONING, 15, "正在通过托管平台客户端浅克隆远程仓库...", null, null);

            GitRepositoryService.ClonedRepoResult cloned = activeProvider.shallowClone(parsedRepo, validRef, jobId);
            clonedDir = cloned.localDir();
            if (currentCommitSha.isBlank()) {
                currentCommitSha = cloned.commitSha();
            }

            leaseHandle.ensureHealthyOrThrow();

            // 2. 阶段二：JavaParser 深度 AST 解析与多语言结构化切片
            updateJobStageWithCas(jobId, fenceToken, currentCommitSha, IndexJobStage.PARSING_AST, 35,
                    "浅克隆完成，正在执行 JavaParser 深度 AST 解析与多语言结构化切片...");
            publishProgress(jobId, repo.getId(), repo.getRepoKey(), currentCommitSha,
                    IndexJobStage.PARSING_AST, 35, "浅克隆完成，正在执行 JavaParser 深度 AST 解析与多语言结构化切片...", null, null);

            RepositoryCodeParser.RepoParseResult parseResult = repositoryCodeParser.parseRepository(clonedDir);
            int fileCount = parseResult.includedFiles().size();
            int chunkCount = parseResult.chunks().size();
            if (chunkCount == 0) {
                throw new BusinessException(400, "仓库中未发现可解析的受支持源码文件");
            }

            String parsedMsg = "AST 解析完成（" + fileCount + " 个源码文件，" + chunkCount + " 个代码符号/切片），正在计算增量向量复用...";
            updateJobStageWithCas(jobId, fenceToken, currentCommitSha, IndexJobStage.PARSING_AST, 52, parsedMsg);
            publishProgress(jobId, repo.getId(), repo.getRepoKey(), currentCommitSha,
                    IndexJobStage.PARSING_AST, 52, parsedMsg, fileCount, chunkCount);

            leaseHandle.ensureHealthyOrThrow();

            // 3. 阶段三：构建符号模型 + 按内容指纹复用旧 Commit 向量 + 增量批量向量化并写入 Qdrant
            int maxEmbeddingChars = Math.max(512, aiProperties.getSiliconflow().getEmbeddingMaxChars());
            List<CodeSymbol> symbols = new ArrayList<>(chunkCount);
            List<String> embeddingTexts = new ArrayList<>(chunkCount);
            Set<String> newPointIds = new LinkedHashSet<>(chunkCount);

            for (int i = 0; i < chunkCount; i++) {
                ParsedCodeChunk chunk = parseResult.chunks().get(i);
                String pointId = buildDeterministicPointId(repo.getId(), currentCommitSha, chunk, i);
                newPointIds.add(pointId);
                symbols.add(toCodeSymbolEntity(pointId, repo.getId(), currentCommitSha, chunk));
                embeddingTexts.add(chunk.buildEmbeddingText(maxEmbeddingChars));
            }

            List<float[]> vectors = resolveVectorsWithIncrementalReuse(
                    jobId, fenceToken, leaseHandle, repo, oldCommitSha, currentCommitSha,
                    symbols, embeddingTexts, fileCount, forceRebuild);

            List<CodeVectorPoint> vectorPoints = new ArrayList<>(chunkCount);
            for (int i = 0; i < chunkCount; i++) {
                ParsedCodeChunk chunk = parseResult.chunks().get(i);
                CodeSymbol symbol = symbols.get(i);
                vectorPoints.add(new CodeVectorPoint(
                        symbol.getPointId(),
                        vectors.get(i),
                        repo.getId(),
                        repo.getRepoKey(),
                        currentCommitSha,
                        chunk.filePath(),
                        chunk.language(),
                        chunk.symbolType().name(),
                        chunk.symbolName(),
                        chunk.qualifiedName(),
                        chunk.signature(),
                        chunk.annotations(),
                        chunk.calledSymbols(),
                        chunk.startLine(),
                        chunk.endLine(),
                        chunk.content()
                ));
            }

            leaseHandle.ensureHealthyOrThrow();

            updateJobStageWithCas(jobId, fenceToken, currentCommitSha, IndexJobStage.EMBEDDING, 85,
                    "向量准备完毕，正在创建 Payload Index 并写入 Qdrant 新版本向量...");
            publishProgress(jobId, repo.getId(), repo.getRepoKey(), currentCommitSha,
                    IndexJobStage.EMBEDDING, 85, "向量准备完毕，正在创建 Payload Index 并写入 Qdrant 新版本向量...", fileCount, chunkCount);

            qdrantVectorService.upsertPoints(vectorPoints);

            // 若是同 Commit 强制重建，提前记录旧 PointId 列表以便切换后删除已移除切片
            List<String> obsoleteSameCommitPointIds = List.of();
            if (currentCommitSha.equals(oldCommitSha)) {
                obsoleteSameCommitPointIds = findObsoletePointIds(repo.getId(), currentCommitSha, newPointIds);
            }

            leaseHandle.ensureHealthyOrThrow();

            // 4. 阶段四：短事务加锁校验 fence_token、重读最新 activate_version，统一锁序 cp_index_job → cp_repo_project
            updateJobStageWithCas(jobId, fenceToken, currentCommitSha, IndexJobStage.SWITCHING, 92,
                    "新 Commit 向量写入完成，正在短事务落库符号表并完成版本确认...");
            publishProgress(jobId, repo.getId(), repo.getRepoKey(), currentCommitSha,
                    IndexJobStage.SWITCHING, 92, "新 Commit 向量写入完成，正在短事务落库符号表并完成版本确认...", fileCount, chunkCount);

            final String finalCommitSha = currentCommitSha;
            final String finalBranch = cloned.resolvedBranch();
            final String completionMessage = "索引完成：共解析 " + fileCount + " 个源码文件、" + chunkCount + " 个 AST 代码符号";

            FinalSwitchOutcome switchOutcome = transactionTemplate.execute(status -> {
                // ① 先锁 cp_index_job 校验围栏令牌并重读最新 activate_version（捕获中途被主动提交升级为 1 的场景）
                IndexJob lockedJob = indexJobMapper.selectByJobIdForUpdate(jobId);
                if (lockedJob == null
                        || IndexJobStage.COMPLETED.name().equals(lockedJob.getStage())
                        || IndexJobStage.FAILED.name().equals(lockedJob.getStage())
                        || !Objects.equals(lockedJob.getFenceToken(), fenceToken)) {
                    throw new StaleFenceTokenException("索引任务围栏令牌失效或已进入终态，回滚放弃落库: jobId=" + jobId);
                }
                boolean shouldActivate = lockedJob.getActivateVersion() == null || lockedJob.getActivateVersion();

                // ② 按统一锁序锁定 cp_repo_project（cp_index_job → cp_repo_project，杜绝交叉死锁）
                RepoProject lockedRepo = repoProjectMapper.selectByIdForUpdate(repo.getId());
                if (lockedRepo == null) {
                    throw new BusinessException(404, "关联仓库元数据不存在: repoId=" + repo.getId());
                }
                String previousActiveCommit = lockedRepo.getActiveCommitSha() == null
                        ? ""
                        : lockedRepo.getActiveCommitSha().trim();

                // ③ 无论是否切换生效指针，均持久化目标 Commit 的 AST 符号切片（保障 PR 可查旧 Commit）
                codeSymbolMapper.delete(new LambdaQueryWrapper<CodeSymbol>()
                        .eq(CodeSymbol::getRepoId, repo.getId())
                        .eq(CodeSymbol::getCommitSha, finalCommitSha));
                for (int start = 0; start < symbols.size(); start += SYMBOL_INSERT_BATCH_SIZE) {
                    List<CodeSymbol> batch = symbols.subList(start, Math.min(symbols.size(), start + SYMBOL_INSERT_BATCH_SIZE));
                    codeSymbolMapper.insertBatch(batch);
                }

                long currentActiveJobId = lockedRepo.getActiveIndexJobId() == null ? 0L : lockedRepo.getActiveIndexJobId();
                long thisJobPk = lockedJob.getId() == null ? 0L : lockedJob.getId();
                boolean versionSwitched = false;
                String finalMsg = completionMessage;

                if (!shouldActivate) {
                    // activate_version = 0：仅建该 Commit 索引，全程绝不修改 cp_repo_project 状态与生效指针
                    finalMsg = "指定 Commit(" + shortSha(finalCommitSha) + ") 辅助索引完成：共解析 "
                            + fileCount + " 个源码文件、" + chunkCount + " 个符号（保持仓库当前生效版本不变）";
                } else if (thisJobPk > 0L && currentActiveJobId > thisJobPk) {
                    // 版本较旧的 activate_version = 1 任务跳过切换，但若仓库处于 INDEXING 须正确恢复状态
                    finalMsg = "已有更新的索引任务生效，本次旧 Commit(" + shortSha(finalCommitSha)
                            + ") 已入库符号并跳过生效版本切换";
                    restoreRepoStatusInsideTx(lockedRepo, jobId, "");
                } else {
                    repoProjectMapper.update(null, new LambdaUpdateWrapper<RepoProject>()
                            .eq(RepoProject::getId, repo.getId())
                            .set(RepoProject::getDefaultBranch, truncate(finalBranch, 64))
                            .set(RepoProject::getActiveCommitSha, finalCommitSha)
                            .set(RepoProject::getActiveIndexJobId, thisJobPk)
                            .set(RepoProject::getSnapshotObject, "")
                            .set(RepoProject::getIndexedFileCount, fileCount)
                            .set(RepoProject::getIndexedChunkCount, chunkCount)
                            .set(RepoProject::getStatus, RepoStatus.READY.name())
                            .set(RepoProject::getLastError, ""));
                    versionSwitched = true;
                }

                int doneRows = indexJobMapper.markCompletedWithFence(jobId, fenceToken, finalCommitSha, truncate(finalMsg, 512));
                if (doneRows <= 0) {
                    throw new StaleFenceTokenException("索引任务终态 CAS 返回 0 行，回滚事务: jobId=" + jobId);
                }
                return new FinalSwitchOutcome(versionSwitched, finalMsg, previousActiveCommit);
            });

            if (switchOutcome == null) {
                return;
            }

            // 数据库事务已提交后，在事务外递增该 repoId + finalCommitSha 的混合检索缓存版本号，使同 Commit 重建后的旧缓存逻辑失效
            invalidateRetrievalCacheQuietly(repo.getId(), finalCommitSha);

            // 5. 仅在真正完成版本切换后清理被替换的旧 Commit 向量与符号；跳过切换或辅助索引绝不删 Qdrant 向量
            if (switchOutcome.versionSwitched()) {
                cleanupPreviousVersionQuietly(
                        repo.getId(),
                        switchOutcome.previousActiveCommit(),
                        finalCommitSha,
                        obsoleteSameCommitPointIds);
            }

            publishProgress(jobId, repo.getId(), repo.getRepoKey(), finalCommitSha,
                    IndexJobStage.COMPLETED, 100, switchOutcome.finalMessage(), fileCount, chunkCount);
            log.info("仓库异步索引全链路完成: jobId={}, repoKey={}, commit={}, switched={}, files={}, chunks={}",
                    jobId, repo.getRepoKey(), finalCommitSha, switchOutcome.versionSwitched(), fileCount, chunkCount);

        } catch (StaleFenceTokenException staleEx) {
            // 围栏失效、租约被回收或硬超时确定性收口：绝不修改数据库、绝不删 Qdrant 向量、绝不发冲突 SSE
            log.warn("索引 Worker 检测到围栏失效/租约丢失，已安全退出且保留外部存储原状: jobId={}, reason={}",
                    jobId, staleEx.getMessage());
        } catch (Throwable ex) {
            if (leaseHandle.isLost()) {
                log.warn("索引 Worker 捕获异常时租约已失效/硬超时，静默退出避免竞态覆写: jobId={}, reason={}",
                        jobId, ex.getMessage());
                return;
            }
            log.error("仓库异步索引失败: jobId={}, repoKey={}, commitSha={}",
                    jobId, repo.getRepoKey(), currentCommitSha, ex);
            // 失败分支一律不删 Qdrant 向量（消除与接管者及在途 PR 审查的删除竞态，交由离线对账 GC 处理）
            String errSummary = sanitizeErrorSummary(ex);
            markFailedWithCas(jobId, fenceToken, repo.getId(), repo.getRepoKey(), currentCommitSha, errSummary);
        } finally {
            if (clonedDir != null && activeProvider != null) {
                activeProvider.cleanupCloneDir(clonedDir);
            }
        }
    }

    private boolean completeByReusingExistingCommit(IndexJob claimedJob,
                                                    RepoProject repo,
                                                    String targetCommitSha,
                                                    long fenceToken) {
        String jobId = claimedJob.getJobId();
        String reuseMsg = "目标 Commit(" + shortSha(targetCommitSha) + ") 已被前序任务完成索引，本次幂等复用";
        Boolean committed = transactionTemplate.execute(status -> {
            IndexJob lockedJob = indexJobMapper.selectByJobIdForUpdate(jobId);
            if (lockedJob == null
                    || IndexJobStage.COMPLETED.name().equals(lockedJob.getStage())
                    || IndexJobStage.FAILED.name().equals(lockedJob.getStage())
                    || !Objects.equals(lockedJob.getFenceToken(), fenceToken)) {
                return false;
            }
            boolean shouldActivate = lockedJob.getActivateVersion() == null || lockedJob.getActivateVersion();
            if (shouldActivate) {
                RepoProject lockedRepo = repoProjectMapper.selectByIdForUpdate(repo.getId());
                if (lockedRepo != null) {
                    long currentActiveJobId = lockedRepo.getActiveIndexJobId() == null ? 0L : lockedRepo.getActiveIndexJobId();
                    long thisJobPk = lockedJob.getId() == null ? 0L : lockedJob.getId();
                    if (thisJobPk == 0L || currentActiveJobId <= thisJobPk) {
                        repoProjectMapper.update(null, new LambdaUpdateWrapper<RepoProject>()
                                .eq(RepoProject::getId, repo.getId())
                                .set(RepoProject::getActiveCommitSha, targetCommitSha)
                                .set(RepoProject::getActiveIndexJobId, thisJobPk)
                                .set(RepoProject::getStatus, RepoStatus.READY.name())
                                .set(RepoProject::getLastError, ""));
                    } else {
                        restoreRepoStatusInsideTx(lockedRepo, jobId, "");
                    }
                }
            }
            return indexJobMapper.markCompletedWithFence(jobId, fenceToken, targetCommitSha, reuseMsg) > 0;
        });
        return Boolean.TRUE.equals(committed);
    }

    private RepoProject ensureRepoProjectExists(CodeHostingProvider.ParsedRepoRef parsed, String defaultBranch) {
        RepoProject existing = repoProjectMapper.selectOne(new LambdaQueryWrapper<RepoProject>()
                .eq(RepoProject::getRepoKey, parsed.repoKey()));
        if (existing != null) {
            return existing;
        }
        try {
            return transactionTemplate.execute(status -> {
                RepoProject inside = repoProjectMapper.selectOne(new LambdaQueryWrapper<RepoProject>()
                        .eq(RepoProject::getRepoKey, parsed.repoKey()));
                if (inside != null) {
                    return inside;
                }
                RepoProject created = RepoProject.builder()
                        .repoKey(parsed.repoKey())
                        .repoUrl(parsed.canonicalUrl())
                        .defaultBranch(defaultBranch)
                        .activeCommitSha("")
                        .activeIndexJobId(0L)
                        .snapshotObject("")
                        .indexedFileCount(0)
                        .indexedChunkCount(0)
                        .status(RepoStatus.PENDING.name())
                        .lastError("")
                        .build();
                repoProjectMapper.insert(created);
                return created;
            });
        } catch (DuplicateKeyException ex) {
            return repoProjectMapper.selectOne(new LambdaQueryWrapper<RepoProject>()
                    .eq(RepoProject::getRepoKey, parsed.repoKey()));
        }
    }

    private boolean isCommitIndexed(RepoProject repo, String commitSha) {
        if (repo == null || repo.getId() == null || commitSha == null || commitSha.isBlank()) {
            return false;
        }
        if (RepoStatus.READY.name().equals(repo.getStatus())
                && commitSha.equals(repo.getActiveCommitSha())) {
            return true;
        }
        return codeSymbolMapper.countByRepoAndCommit(repo.getId(), commitSha) > 0;
    }

    private IndexJob findActiveRunningJob(Long repoId, String commitSha) {
        if (repoId == null || commitSha == null || commitSha.isBlank()) {
            return null;
        }
        return indexJobMapper.selectActiveRunningSameCommit(repoId, commitSha);
    }

    private void waitForInFlightJobOutsideTransaction(String jobId) {
        long maxWaitMs = Math.max(30L, codePulseProperties.getQueue().getIndexMaxExecutionSeconds()) * 1000L;
        long deadline = System.currentTimeMillis() + maxWaitMs;
        while (System.currentTimeMillis() < deadline) {
            if (indexJobMapper.countIfJobStillActive(jobId) == 0L) {
                return;
            }
            try {
                Thread.sleep(WAIT_POLL_INTERVAL_MS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new StaleFenceTokenException("等待在途索引任务完成时线程被中断: jobId=" + jobId);
            }
        }
        log.warn("等待在途索引任务超时退出: jobId={}", jobId);
    }

    /**
     * 基于旧生效 Commit 的代码切片指纹增量复用 Qdrant 已有向量，仅对新增或变更切片调用上游 Embedding API。
     */
    private List<float[]> resolveVectorsWithIncrementalReuse(String jobId,
                                                             long fenceToken,
                                                             JobLeaseHeartbeatManager.LeaseHandle leaseHandle,
                                                             RepoProject repo,
                                                             String oldCommitSha,
                                                             String currentCommitSha,
                                                             List<CodeSymbol> newSymbols,
                                                             List<String> embeddingTexts,
                                                             int fileCount,
                                                             boolean forceRebuild) {
        int chunkCount = newSymbols.size();
        float[][] resolvedVectors = new float[chunkCount][];
        int reusedCount = 0;

        if (!forceRebuild && oldCommitSha != null && !oldCommitSha.isBlank()) {
            try {
                Map<String, String> oldFingerprintToPointId = loadOldCommitFingerprints(repo.getId(), oldCommitSha);
                if (!oldFingerprintToPointId.isEmpty()) {
                    Map<Integer, String> candidateReusable = new LinkedHashMap<>();
                    Set<String> neededOldPointIds = new LinkedHashSet<>();
                    for (int i = 0; i < chunkCount; i++) {
                        String fp = buildReuseFingerprint(newSymbols.get(i));
                        String oldPointId = oldFingerprintToPointId.get(fp);
                        if (oldPointId != null && !oldPointId.isBlank()) {
                            candidateReusable.put(i, oldPointId);
                            neededOldPointIds.add(oldPointId);
                        }
                    }
                    if (!neededOldPointIds.isEmpty()) {
                        Map<String, float[]> fetchedOldVectors = qdrantVectorService.retrieveVectorsByPointIds(
                                new ArrayList<>(neededOldPointIds));
                        for (Map.Entry<Integer, String> entry : candidateReusable.entrySet()) {
                            float[] vec = fetchedOldVectors.get(entry.getValue());
                            if (vec != null && vec.length > 0) {
                                resolvedVectors[entry.getKey()] = vec;
                                reusedCount++;
                            }
                        }
                    }
                }
            } catch (Exception ex) {
                log.warn("增量复用旧 Commit 向量异常，已平滑降级为全量向量化: repoId={}, oldCommit={}, reason={}",
                        repo.getId(), shortSha(oldCommitSha), ex.getMessage());
                reusedCount = 0;
                for (int i = 0; i < chunkCount; i++) {
                    resolvedVectors[i] = null;
                }
            }
        }

        List<Integer> missingIndexes = new ArrayList<>();
        List<String> textsToEmbed = new ArrayList<>();
        for (int i = 0; i < chunkCount; i++) {
            if (resolvedVectors[i] == null) {
                missingIndexes.add(i);
                textsToEmbed.add(embeddingTexts.get(i));
            }
        }

        if (textsToEmbed.isEmpty()) {
            String msg = "增量命中 100%（复用 " + reusedCount + " / " + chunkCount + " 个未变更切片向量，零 Embedding 消耗）";
            log.info("仓库 {} 增量索引全部命中复用: jobId={}, reused={}", repo.getRepoKey(), jobId, reusedCount);
            updateJobStageWithCas(jobId, fenceToken, currentCommitSha, IndexJobStage.EMBEDDING, 82, msg);
            publishProgress(jobId, repo.getId(), repo.getRepoKey(), currentCommitSha,
                    IndexJobStage.EMBEDDING, 82, msg, fileCount, chunkCount);
        } else {
            String embedStartMsg = reusedCount > 0
                    ? "增量复用 " + reusedCount + " 个未变更切片向量，仅对 " + textsToEmbed.size() + " 个新增/变更切片执行向量化..."
                    : "正在对 " + chunkCount + " 个符号切片执行批量向量化...";
            updateJobStageWithCas(jobId, fenceToken, currentCommitSha, IndexJobStage.EMBEDDING, 60, embedStartMsg);
            publishProgress(jobId, repo.getId(), repo.getRepoKey(), currentCommitSha,
                    IndexJobStage.EMBEDDING, 60, embedStartMsg, fileCount, chunkCount);

            AtomicInteger lastReportedProgress = new AtomicInteger(60);
            int totalToEmbed = textsToEmbed.size();
            final int reusedSnapshot = reusedCount;
            List<float[]> freshlyComputed = embeddingService.embedTexts(textsToEmbed, completed -> {
                leaseHandle.ensureHealthyOrThrow();
                int totalDone = reusedSnapshot + completed;
                int pct = 60 + (int) Math.round((completed * 22.0) / totalToEmbed);
                if (pct > lastReportedProgress.get()) {
                    lastReportedProgress.set(pct);
                    String msg = reusedSnapshot > 0
                            ? "向量化进度 " + totalDone + " / " + chunkCount + "（已复用 " + reusedSnapshot + "）"
                            : "向量化进度 " + completed + " / " + chunkCount;
                    updateJobStageWithCas(jobId, fenceToken, currentCommitSha, IndexJobStage.EMBEDDING, pct, msg);
                    publishProgress(jobId, repo.getId(), repo.getRepoKey(), currentCommitSha,
                            IndexJobStage.EMBEDDING, pct, msg, fileCount, chunkCount);
                }
            });

            for (int i = 0; i < missingIndexes.size(); i++) {
                resolvedVectors[missingIndexes.get(i)] = freshlyComputed.get(i);
            }
            if (reusedCount > 0) {
                log.info("仓库 {} 完成增量向量化: jobId={}, reused={}, computed={}, total={}",
                        repo.getRepoKey(), jobId, reusedCount, textsToEmbed.size(), chunkCount);
            }
        }

        List<float[]> finalList = new ArrayList<>(chunkCount);
        for (int i = 0; i < chunkCount; i++) {
            finalList.add(resolvedVectors[i]);
        }
        return finalList;
    }

    private Map<String, String> loadOldCommitFingerprints(Long repoId, String oldCommitSha) {
        List<CodeSymbol> oldRows = codeSymbolMapper.selectList(new LambdaQueryWrapper<CodeSymbol>()
                .select(CodeSymbol::getPointId, CodeSymbol::getFilePath, CodeSymbol::getSymbolType,
                        CodeSymbol::getQualifiedName, CodeSymbol::getSignature,
                        CodeSymbol::getAnnotations, CodeSymbol::getContentHash)
                .eq(CodeSymbol::getRepoId, repoId)
                .eq(CodeSymbol::getCommitSha, oldCommitSha));
        if (oldRows == null || oldRows.isEmpty()) {
            return Map.of();
        }
        Map<String, String> map = new HashMap<>(oldRows.size());
        for (CodeSymbol row : oldRows) {
            if (row.getPointId() != null && !row.getPointId().isBlank()
                    && row.getContentHash() != null && !row.getContentHash().isBlank()) {
                map.putIfAbsent(buildReuseFingerprint(row), row.getPointId());
            }
        }
        return map;
    }

    private String buildReuseFingerprint(CodeSymbol symbol) {
        return nullSafe(symbol.getFilePath()) + "|"
                + nullSafe(symbol.getSymbolType()) + "|"
                + nullSafe(symbol.getQualifiedName()) + "|"
                + nullSafe(symbol.getSignature()) + "|"
                + nullSafe(symbol.getAnnotations()) + "|"
                + nullSafe(symbol.getContentHash());
    }

    private String nullSafe(String s) {
        return s == null ? "" : s;
    }

    private void invalidateRetrievalCacheQuietly(Long repoId, String commitSha) {
        try {
            retrievalCacheService.bumpIndexVersion(repoId, commitSha);
        } catch (Exception ex) {
            // Redis 故障仅记告警，不阻断索引任务；最坏不一致时长由混合检索缓存最大 TTL（35 分钟）兜底
            log.warn("递增混合检索缓存版本号失败（不影响索引任务，旧缓存将由 TTL 自然过期兜底）: repoId={}, commit={}, reason={}",
                    repoId, shortSha(commitSha), ex.getMessage());
        }
    }

    private void cleanupPreviousVersionQuietly(Long repoId,
                                               String oldCommitSha,
                                               String newCommitSha,
                                               List<String> obsoleteSameCommitPointIds) {
        if (!oldCommitSha.isBlank() && !oldCommitSha.equals(newCommitSha)) {
            try {
                qdrantVectorService.deleteByRepoAndCommit(repoId, oldCommitSha);
            } catch (Exception ex) {
                log.warn("清理旧 Commit Qdrant 向量失败（新版本已生效不受影响）: repoId={}, oldCommit={}, reason={}",
                        repoId, oldCommitSha, ex.getMessage());
            }
            try {
                transactionTemplate.executeWithoutResult(status -> codeSymbolMapper.delete(
                        new LambdaQueryWrapper<CodeSymbol>()
                                .eq(CodeSymbol::getRepoId, repoId)
                                .eq(CodeSymbol::getCommitSha, oldCommitSha)));
                log.info("已清理旧 Commit 符号表记录: repoId={}, oldCommit={}", repoId, oldCommitSha);
            } catch (Exception ex) {
                log.warn("清理旧 Commit 符号表记录失败: repoId={}, oldCommit={}, reason={}",
                        repoId, oldCommitSha, ex.getMessage());
            }
        } else if (!obsoleteSameCommitPointIds.isEmpty()) {
            try {
                qdrantVectorService.deleteByPointIds(obsoleteSameCommitPointIds);
            } catch (Exception ex) {
                log.warn("清理同 Commit 过期 Qdrant 点位失败: repoId={}, commit={}, reason={}",
                        repoId, newCommitSha, ex.getMessage());
            }
        }
    }

    private List<String> findObsoletePointIds(Long repoId, String commitSha, Set<String> newPointIds) {
        List<CodeSymbol> existing = codeSymbolMapper.selectList(new LambdaQueryWrapper<CodeSymbol>()
                .select(CodeSymbol::getPointId)
                .eq(CodeSymbol::getRepoId, repoId)
                .eq(CodeSymbol::getCommitSha, commitSha));
        List<String> obsolete = new ArrayList<>();
        for (CodeSymbol row : existing) {
            if (row.getPointId() != null && !newPointIds.contains(row.getPointId())) {
                obsolete.add(row.getPointId());
            }
        }
        return obsolete;
    }

    private void updateJobAndRepoStarting(String jobId,
                                          long fenceToken,
                                          Long repoId,
                                          boolean activateVersion,
                                          IndexJobStage stage,
                                          int progress,
                                          String message) {
        transactionTemplate.executeWithoutResult(status -> {
            int updated = indexJobMapper.updateStageWithFence(
                    jobId, fenceToken, "", stage.name(), progress, truncate(message, 512));
            if (updated <= 0) {
                throw new StaleFenceTokenException("索引任务开始阶段围栏令牌失效: jobId=" + jobId);
            }
            // activate_version = 0 的辅助任务全程绝不修改 cp_repo_project 状态
            if (activateVersion) {
                repoProjectMapper.update(null, new LambdaUpdateWrapper<RepoProject>()
                        .eq(RepoProject::getId, repoId)
                        .set(RepoProject::getStatus, RepoStatus.INDEXING.name())
                        .set(RepoProject::getLastError, ""));
            }
        });
    }

    private void updateJobStageWithCas(String jobId,
                                       long fenceToken,
                                       String commitSha,
                                       IndexJobStage stage,
                                       int progress,
                                       String message) {
        transactionTemplate.executeWithoutResult(status -> {
            int updated = indexJobMapper.updateStageWithFence(
                    jobId, fenceToken, commitSha == null ? "" : commitSha, stage.name(), progress, truncate(message, 512));
            if (updated <= 0) {
                throw new StaleFenceTokenException("索引任务阶段推进围栏令牌失效: jobId=" + jobId + ", stage=" + stage);
            }
        });
    }

    private void markFailedWithCas(String jobId,
                                   long fenceToken,
                                   Long repoId,
                                   String repoKey,
                                   String commitSha,
                                   String errSummary) {
        boolean transitioned = false;
        try {
            transitioned = Boolean.TRUE.equals(transactionTemplate.execute(status -> {
                IndexJob lockedJob = indexJobMapper.selectByJobIdForUpdate(jobId);
                int rows = indexJobMapper.markFailedWithFence(jobId, fenceToken, truncate(errSummary, 512));
                if (rows <= 0) {
                    return false;
                }
                boolean shouldTouchRepo = lockedJob == null
                        || lockedJob.getActivateVersion() == null
                        || lockedJob.getActivateVersion();
                if (shouldTouchRepo && repoId != null) {
                    RepoProject lockedRepo = repoProjectMapper.selectByIdForUpdate(repoId);
                    if (lockedRepo != null) {
                        restoreRepoStatusInsideTx(lockedRepo, jobId, truncate(errSummary, 512));
                    }
                }
                return true;
            }));
        } catch (Exception dbEx) {
            log.error("回写任务失败状态至数据库异常: jobId={}", jobId, dbEx);
        }
        if (transitioned) {
            publishProgress(jobId, repoId, repoKey, commitSha, IndexJobStage.FAILED, 100, errSummary, null, null);
        }
    }

    private void restoreRepoStatusInsideTx(RepoProject lockedRepo, String excludeJobId, String errorMsg) {
        if (lockedRepo == null || lockedRepo.getId() == null) {
            return;
        }
        if (!RepoStatus.INDEXING.name().equals(lockedRepo.getStatus())
                && !RepoStatus.PENDING.name().equals(lockedRepo.getStatus())) {
            return;
        }
        if (indexJobMapper.countOtherActiveActivatingJobs(lockedRepo.getId(), excludeJobId) > 0) {
            return;
        }
        String fallbackStatus = (lockedRepo.getActiveCommitSha() != null && !lockedRepo.getActiveCommitSha().isBlank())
                ? RepoStatus.READY.name()
                : RepoStatus.FAILED.name();
        repoProjectMapper.update(null, new LambdaUpdateWrapper<RepoProject>()
                .eq(RepoProject::getId, lockedRepo.getId())
                .set(RepoProject::getStatus, fallbackStatus)
                .set(RepoProject::getLastError, errorMsg == null ? "" : errorMsg));
    }

    private void publishProgress(String jobId,
                                 Long repoId,
                                 String repoKey,
                                 String commitSha,
                                 IndexJobStage stage,
                                 int progress,
                                 String message,
                                 Integer fileCount,
                                 Integer chunkCount) {
        IndexJobEvent event = IndexJobEvent.builder()
                .jobId(jobId)
                .repoId(repoId)
                .repoKey(repoKey)
                .commitSha(commitSha)
                .stage(stage.name())
                .progress(progress)
                .message(message)
                .indexedFileCount(fileCount)
                .indexedChunkCount(chunkCount)
                .timestamp(OffsetDateTime.now().toString())
                .build();
        taskEventService.publish(event);
    }

    private CodeSymbol toCodeSymbolEntity(String pointId, Long repoId, String commitSha, ParsedCodeChunk chunk) {
        String content = chunk.content() == null ? "" : chunk.content();
        return CodeSymbol.builder()
                .pointId(pointId)
                .repoId(repoId)
                .commitSha(commitSha)
                .filePath(truncate(chunk.filePath(), 512))
                .language(truncate(chunk.language(), 32))
                .symbolType(chunk.symbolType().name())
                .symbolName(truncate(chunk.symbolName(), 256))
                .qualifiedName(truncate(chunk.qualifiedName(), 512))
                .signature(truncate(chunk.signature(), 1024))
                .annotations(toBoundedJsonArray(chunk.annotations(), 1024))
                .calledSymbols(toBoundedJsonArray(chunk.calledSymbols(), 16000))
                .startLine(chunk.startLine())
                .endLine(chunk.endLine())
                .content(content)
                .contentHash(sha256Hex(content))
                .build();
    }

    private String buildDeterministicPointId(Long repoId, String commitSha, ParsedCodeChunk chunk, int ordinal) {
        String seed = repoId + "|" + commitSha + "|" + chunk.filePath() + "|"
                + chunk.startLine() + "|" + chunk.endLine() + "|"
                + chunk.symbolType().name() + "|" + chunk.qualifiedName() + "|" + ordinal;
        return UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private String toBoundedJsonArray(List<String> items, int maxLen) {
        if (items == null || items.isEmpty()) {
            return "[]";
        }
        List<String> bounded = new ArrayList<>();
        for (String item : items) {
            if (item == null || item.isBlank()) {
                continue;
            }
            bounded.add(item);
            String candidate = writeJsonQuietly(bounded);
            if (candidate.length() > maxLen) {
                bounded.remove(bounded.size() - 1);
                break;
            }
        }
        return writeJsonQuietly(bounded);
    }

    private String writeJsonQuietly(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (JsonProcessingException ex) {
            return "[]";
        }
    }

    private String sanitizeErrorSummary(Throwable ex) {
        if (ex instanceof BusinessException bex && bex.getMessage() != null && !bex.getMessage().isBlank()) {
            return truncate(bex.getMessage(), 500);
        }
        String msg = ex.getMessage();
        if (msg == null || msg.isBlank()) {
            return "索引执行发生内部错误，请查看服务端日志排查";
        }
        return truncate("索引执行失败: " + msg, 500);
    }

    private String truncate(String value, int maxLen) {
        if (value == null) {
            return "";
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    private String shortSha(String sha) {
        if (sha == null) {
            return "";
        }
        return sha.length() <= 8 ? sha : sha.substring(0, 8);
    }

    private String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JDK 缺少 SHA-256 摘要实现", ex);
        }
    }

    /**
     * PR 按需索引确认结果（明确返回可用于隔离检索的 Commit SHA）。
     */
    public record EnsuredIndexResult(RepoProject repo, String indexedCommitSha) {
    }

    private record FinalSwitchOutcome(boolean versionSwitched, String finalMessage, String previousActiveCommit) {
    }

    private record PreClaimDecision(boolean alreadyReady, RepoProject repo, String waitJobId, IndexJob claimedJob) {
        static PreClaimDecision alreadyReady(RepoProject repo) {
            return new PreClaimDecision(true, repo, null, null);
        }

        static PreClaimDecision waitExisting(String waitJobId) {
            return new PreClaimDecision(false, null, waitJobId, null);
        }

        static PreClaimDecision claimed(IndexJob claimedJob) {
            return new PreClaimDecision(false, null, null, claimedJob);
        }
    }
}

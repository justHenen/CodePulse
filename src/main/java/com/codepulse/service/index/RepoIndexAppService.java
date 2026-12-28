package com.codepulse.service.index;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.codepulse.dto.CodeSymbolVO;
import com.codepulse.dto.IndexJobEvent;
import com.codepulse.dto.IndexJobVO;
import com.codepulse.dto.RepoDetailVO;
import com.codepulse.dto.RepoProjectVO;
import com.codepulse.dto.SubmitRepoIndexRequest;
import com.codepulse.dto.SubmitRepoIndexResponse;
import com.codepulse.dto.SymbolPageVO;
import com.codepulse.entity.CodeSymbol;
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
import com.codepulse.service.git.CodeHostingProvider;
import com.codepulse.service.git.CodeHostingProviderRegistry;
import com.codepulse.service.git.GitRepositoryService;
import com.codepulse.service.queue.JobQueueWakeupPublisher;
import com.codepulse.service.security.RateLimitAndQuotaService;
import com.codepulse.service.security.RedisMutexLock;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 仓库接入、持久化租约任务提交、隔离符号查询与 SSE 进度订阅应用服务。
 * <p>
 * 严格遵循“事务外探测远程 HEAD → 轻量 Redis 短提交锁原子判重与落库 QUEUED（零双写窗口）→ 锁在事务提交后释放 → 广播唤醒与 SSE”边界；
 * 若主动提交复用进行中的 {@code activate_version = 0} 辅助索引任务，将原子将其升级为 {@code 1} 并退还重复预扣 AI 额度。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RepoIndexAppService {

    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {
    };
    private static final String SUBMIT_LOCK_KEY_PREFIX = "codepulse:lock:submit-index:";
    private static final Duration SUBMIT_LOCK_WAIT = Duration.ofSeconds(3);
    private static final Duration SUBMIT_LOCK_TTL = Duration.ofSeconds(10);

    private final CodeHostingProviderRegistry hostingProviderRegistry;
    private final JobQueueWakeupPublisher wakeupPublisher;
    private final TaskEventService taskEventService;
    private final RedisMutexLock redisMutexLock;
    private final RateLimitAndQuotaService rateLimitAndQuotaService;
    private final TransactionTemplate transactionTemplate;
    private final RepoProjectMapper repoProjectMapper;
    private final IndexJobMapper indexJobMapper;
    private final CodeSymbolMapper codeSymbolMapper;
    private final ObjectMapper objectMapper;

    /**
     * 校验远程仓库白名单地址、探测最新 Commit SHA 并持久化入队 AST 索引任务。
     *
     * @param request 提交仓库索引请求
     * @return 索引任务受理响应
     */
    public SubmitRepoIndexResponse submitIndexJob(SubmitRepoIndexRequest request) {
        CodeHostingProviderRegistry.ResolvedRepo resolved = hostingProviderRegistry.resolveForRepoUrl(request.getRepoUrl());
        CodeHostingProvider provider = resolved.provider();
        CodeHostingProvider.ParsedRepoRef parsed = resolved.repo();
        String validRef = provider.validateOptionalRef(request.getBranch());

        AuthPrincipal currentUser = AuthContext.get();
        Long submitterUserId = currentUser != null ? currentUser.userId() : null;
        String quotaDate = AuthContext.getQuotaDate();

        // 1. 事务外执行远程 ls-remote 探测，获取精确 Commit SHA 与默认分支
        GitRepositoryService.RemoteHeadInfo remoteHead = provider.resolveRemoteHead(parsed, validRef);
        String targetBranch = remoteHead.resolvedBranch();
        String targetCommitSha = remoteHead.commitSha();

        // 2. 轻量短提交互斥锁包裹短事务，严格在事务提交后于 finally 释放锁
        String submitLockKey = buildSubmitLockKey(parsed.canonicalUrl(), targetCommitSha);
        RedisMutexLock.LockHandle lockHandle = null;
        EnqueueOutcome outcome;
        try {
            lockHandle = redisMutexLock.tryLock(submitLockKey, SUBMIT_LOCK_WAIT, SUBMIT_LOCK_TTL);
            if (lockHandle == null) {
                throw new BusinessException(409, "仓库 " + parsed.repoKey() + " 的 Commit(" + shortSha(targetCommitSha)
                        + ") 正在受理提交中，请勿重复点击");
            }

            // 3. 短事务落库 cp_repo_project 与 cp_index_job（事务提交即可靠入队，零双写窗口）
            outcome = transactionTemplate.execute(status -> {
                RepoProject existing = repoProjectMapper.selectOne(new LambdaQueryWrapper<RepoProject>()
                        .eq(RepoProject::getRepoKey, parsed.repoKey()));

                if (existing != null
                        && RepoStatus.READY.name().equals(existing.getStatus())
                        && targetCommitSha.equals(existing.getActiveCommitSha())
                        && !request.isForce()) {
                    IndexJob latestJob = indexJobMapper.selectOne(new LambdaQueryWrapper<IndexJob>()
                            .eq(IndexJob::getRepoId, existing.getId())
                            .eq(IndexJob::getCommitSha, targetCommitSha)
                            .orderByDesc(IndexJob::getId)
                            .last("LIMIT 1"));
                    return new EnqueueOutcome(
                            existing.getId(),
                            existing.getRepoKey(),
                            existing.getRepoUrl(),
                            existing.getDefaultBranch(),
                            targetCommitSha,
                            latestJob != null ? latestJob.getJobId() : "",
                            IndexJobStage.COMPLETED.name(),
                            100,
                            true,
                            false
                    );
                }

                if (existing != null) {
                    IndexJob activeJob = indexJobMapper.selectOne(new LambdaQueryWrapper<IndexJob>()
                            .eq(IndexJob::getRepoId, existing.getId())
                            .eq(IndexJob::getCommitSha, targetCommitSha)
                            .notIn(IndexJob::getStage, IndexJobStage.COMPLETED.name(), IndexJobStage.FAILED.name())
                            .orderByDesc(IndexJob::getId)
                            .last("LIMIT 1"));
                    if (activeJob != null) {
                        // 若该进行中任务是由 PR 触发的 activate_version=0 辅助任务，原子升级为 1 并无缝复用返回
                        if (Boolean.FALSE.equals(activeJob.getActivateVersion()) && activeJob.getId() != null) {
                            int upgraded = indexJobMapper.upgradeActivateVersion(activeJob.getId());
                            if (upgraded > 0) {
                                log.info("主动提交复用进行中的辅助索引任务并原子升级 activate_version=1: jobId={}, repoKey={}, commit={}",
                                        activeJob.getJobId(), existing.getRepoKey(), shortSha(targetCommitSha));
                                return new EnqueueOutcome(
                                        existing.getId(),
                                        existing.getRepoKey(),
                                        existing.getRepoUrl(),
                                        targetBranch,
                                        targetCommitSha,
                                        activeJob.getJobId(),
                                        activeJob.getStage(),
                                        activeJob.getProgress() != null ? activeJob.getProgress() : 10,
                                        false,
                                        true
                                );
                            }
                            // 升级返回 0 行：可能刚好完成或已被另一提交升级，重读状态确认
                            IndexJob refreshed = indexJobMapper.selectById(activeJob.getId());
                            if (refreshed != null
                                    && !IndexJobStage.COMPLETED.name().equals(refreshed.getStage())
                                    && !IndexJobStage.FAILED.name().equals(refreshed.getStage())) {
                                throw new BusinessException(409, "仓库 " + parsed.repoKey()
                                        + " 当前 Commit 已有排队或执行中的索引任务: " + refreshed.getJobId());
                            }
                        } else {
                            throw new BusinessException(409, "仓库 " + parsed.repoKey()
                                    + " 当前 Commit 已有排队或执行中的索引任务: " + activeJob.getJobId());
                        }
                    }
                } else {
                    existing = RepoProject.builder()
                            .repoKey(parsed.repoKey())
                            .repoUrl(parsed.canonicalUrl())
                            .defaultBranch(targetBranch)
                            .activeCommitSha("")
                            .activeIndexJobId(0L)
                            .snapshotObject("")
                            .indexedFileCount(0)
                            .indexedChunkCount(0)
                            .status(RepoStatus.PENDING.name())
                            .lastError("")
                            .build();
                    repoProjectMapper.insert(existing);
                }

                String jobId = "job-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                // queuedAt 交由 MySQL DEFAULT CURRENT_TIMESTAMP 填充，严格统一数据库服务端时钟防跨节点漂移
                IndexJob job = IndexJob.builder()
                        .jobId(jobId)
                        .repoId(existing.getId())
                        .targetRef(targetBranch)
                        .commitSha(targetCommitSha)
                        .forceRebuild(request.isForce())
                        .activateVersion(true)
                        .submitterUserId(submitterUserId)
                        .quotaDate(quotaDate == null ? "" : quotaDate)
                        .stage(IndexJobStage.QUEUED.name())
                        .progress(5)
                        .message("任务已持久化入队，等待 Worker 抢占执行...")
                        .workerId("")
                        .fenceToken(0L)
                        .attemptCount(0)
                        .build();
                indexJobMapper.insert(job);

                return new EnqueueOutcome(
                        existing.getId(),
                        existing.getRepoKey(),
                        existing.getRepoUrl(),
                        targetBranch,
                        targetCommitSha,
                        jobId,
                        IndexJobStage.QUEUED.name(),
                        5,
                        false,
                        false
                );
            });
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(503, "受理索引请求被中断，请稍后重试");
        } finally {
            // 严格在数据库事务提交完成后释放短提交锁
            redisMutexLock.unlock(lockHandle);
        }

        if (outcome == null) {
            throw new BusinessException(500, "创建仓库索引任务失败");
        }

        if (outcome.alreadyIndexed()) {
            rateLimitAndQuotaService.refundDailyAiQuota(submitterUserId, quotaDate);
            return SubmitRepoIndexResponse.builder()
                    .repoId(outcome.repoId())
                    .repoKey(outcome.repoKey())
                    .repoUrl(outcome.repoUrl())
                    .branch(outcome.branch())
                    .commitSha(outcome.commitSha())
                    .jobId(outcome.jobId())
                    .stage(IndexJobStage.COMPLETED.name())
                    .progress(100)
                    .alreadyIndexed(true)
                    .message("目标 Commit(" + shortSha(outcome.commitSha()) + ") 已完成索引，直接复用现有版本；如需重建请勾选强制重建")
                    .build();
        }

        if (outcome.reusedUpgradedInFlight()) {
            rateLimitAndQuotaService.refundDailyAiQuota(submitterUserId, quotaDate);
            return SubmitRepoIndexResponse.builder()
                    .repoId(outcome.repoId())
                    .repoKey(outcome.repoKey())
                    .repoUrl(outcome.repoUrl())
                    .branch(outcome.branch())
                    .commitSha(outcome.commitSha())
                    .jobId(outcome.jobId())
                    .stage(outcome.stage())
                    .progress(outcome.progress())
                    .alreadyIndexed(false)
                    .message("已复用进行中的同 Commit 索引任务并升级为生效版本切换，可通过 SSE 订阅实时进度")
                    .build();
        }

        // 4. 事务提交后广播初始 QUEUED 事件与轻量队列唤醒信号（即使 Redis 抖动，兜底轮询仍会在 2s 内拉起）
        taskEventService.publish(IndexJobEvent.builder()
                .jobId(outcome.jobId())
                .repoId(outcome.repoId())
                .repoKey(outcome.repoKey())
                .commitSha(outcome.commitSha())
                .stage(IndexJobStage.QUEUED.name())
                .progress(5)
                .message("任务已持久化入队，等待 Worker 抢占执行...")
                .timestamp(OffsetDateTime.now().toString())
                .build());
        wakeupPublisher.notifyIndexQueued();

        return SubmitRepoIndexResponse.builder()
                .repoId(outcome.repoId())
                .repoKey(outcome.repoKey())
                .repoUrl(outcome.repoUrl())
                .branch(outcome.branch())
                .commitSha(outcome.commitSha())
                .jobId(outcome.jobId())
                .stage(IndexJobStage.QUEUED.name())
                .progress(5)
                .alreadyIndexed(false)
                .message("索引任务已持久化提交至异步队列，可通过 SSE 订阅实时进度")
                .build();
    }

    /**
     * 按规范仓库地址与 Commit SHA 生成提交期短互斥锁键。
     */
    public String buildSubmitLockKey(String repoUrl, String commitSha) {
        String normalizedUrl = repoUrl == null ? "" : repoUrl.trim().toLowerCase(Locale.ROOT);
        String normalizedSha = commitSha == null ? "" : commitSha.trim().toLowerCase(Locale.ROOT);
        return SUBMIT_LOCK_KEY_PREFIX + sha256Hex(normalizedUrl + "#" + normalizedSha);
    }

    /**
     * 查询所有已接入的代码仓库列表（按更新时间倒序）。
     */
    public List<RepoProjectVO> listRepos() {
        List<RepoProject> repos = repoProjectMapper.selectList(new LambdaQueryWrapper<RepoProject>()
                .orderByDesc(RepoProject::getUpdatedAt)
                .orderByDesc(RepoProject::getId));
        return repos.stream().map(this::toRepoVO).toList();
    }

    /**
     * 查询单个仓库详情及其最近 10 次索引任务历史。
     */
    public RepoDetailVO getRepoDetail(Long repoId) {
        RepoProject repo = repoProjectMapper.selectById(repoId);
        if (repo == null) {
            throw new BusinessException(404, "未找到指定仓库: repoId=" + repoId);
        }
        List<IndexJob> jobs = indexJobMapper.selectList(new LambdaQueryWrapper<IndexJob>()
                .eq(IndexJob::getRepoId, repoId)
                .orderByDesc(IndexJob::getId)
                .last("LIMIT 10"));
        List<IndexJobVO> jobVOs = jobs.stream()
                .map(j -> toJobVO(j, repo.getRepoKey()))
                .toList();
        return RepoDetailVO.builder()
                .repo(toRepoVO(repo))
                .recentJobs(jobVOs)
                .build();
    }

    /**
     * 按 {@code repoId + commitSha} 强制隔离条件分页查询已解析 AST 代码符号与切片清单。
     */
    public SymbolPageVO queryRepoSymbols(Long repoId,
                                         String commitSha,
                                         String language,
                                         String symbolType,
                                         String keyword,
                                         int page,
                                         int size) {
        RepoProject repo = repoProjectMapper.selectById(repoId);
        if (repo == null) {
            throw new BusinessException(404, "未找到指定仓库: repoId=" + repoId);
        }
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(100, size));

        String effectiveCommit = (commitSha != null && !commitSha.isBlank())
                ? commitSha.trim()
                : (repo.getActiveCommitSha() == null ? "" : repo.getActiveCommitSha().trim());

        if (effectiveCommit.isBlank()) {
            return SymbolPageVO.builder()
                    .repoId(repo.getId())
                    .repoKey(repo.getRepoKey())
                    .commitSha("")
                    .total(0)
                    .page(safePage)
                    .size(safeSize)
                    .languageStats(Map.of())
                    .items(List.of())
                    .build();
        }

        String langFilter = normalizeOptionalFilter(language);
        String typeFilter = normalizeOptionalFilter(symbolType);
        String kwFilter = normalizeOptionalFilter(keyword);

        long total = codeSymbolMapper.countScopedSymbols(repo.getId(), effectiveCommit, langFilter, typeFilter, kwFilter);
        int offset = (safePage - 1) * safeSize;
        List<CodeSymbol> rows = total == 0
                ? List.of()
                : codeSymbolMapper.selectScopedSymbolsPage(repo.getId(), effectiveCommit, langFilter, typeFilter, kwFilter, offset, safeSize);

        Map<String, Long> langStats = new LinkedHashMap<>();
        for (Map<String, Object> row : codeSymbolMapper.countLanguageStats(repo.getId(), effectiveCommit)) {
            Object langObj = row.get("language");
            Object cntObj = row.get("cnt");
            if (langObj != null && cntObj instanceof Number num) {
                langStats.put(langObj.toString(), num.longValue());
            }
        }

        return SymbolPageVO.builder()
                .repoId(repo.getId())
                .repoKey(repo.getRepoKey())
                .commitSha(effectiveCommit)
                .total(total)
                .page(safePage)
                .size(safeSize)
                .languageStats(langStats)
                .items(rows.stream().map(this::toSymbolVO).toList())
                .build();
    }

    /**
     * 查询单个异步索引任务状态快照。
     */
    public IndexJobVO getJob(String jobId) {
        IndexJob job = indexJobMapper.selectOne(new LambdaQueryWrapper<IndexJob>()
                .eq(IndexJob::getJobId, jobId));
        if (job == null) {
            throw new BusinessException(404, "未找到指定索引任务: " + jobId);
        }
        RepoProject repo = repoProjectMapper.selectById(job.getRepoId());
        return toJobVO(job, repo != null ? repo.getRepoKey() : "");
    }

    /**
     * 订阅指定异步索引任务的 SSE 实时进度事件流。
     */
    public SseEmitter subscribeJobEvents(String jobId) {
        IndexJob job = indexJobMapper.selectOne(new LambdaQueryWrapper<IndexJob>()
                .eq(IndexJob::getJobId, jobId));
        if (job == null) {
            throw new BusinessException(404, "未找到指定索引任务: " + jobId);
        }
        RepoProject repo = repoProjectMapper.selectById(job.getRepoId());
        IndexJobEvent snapshot = IndexJobEvent.builder()
                .jobId(job.getJobId())
                .repoId(job.getRepoId())
                .repoKey(repo != null ? repo.getRepoKey() : "")
                .commitSha(job.getCommitSha())
                .stage(job.getStage())
                .progress(job.getProgress() != null ? job.getProgress() : 0)
                .message(job.getMessage())
                .indexedFileCount(repo != null ? repo.getIndexedFileCount() : null)
                .indexedChunkCount(repo != null ? repo.getIndexedChunkCount() : null)
                .timestamp(OffsetDateTime.now().toString())
                .build();
        return taskEventService.subscribe(jobId, snapshot);
    }

    private RepoProjectVO toRepoVO(RepoProject entity) {
        return RepoProjectVO.builder()
                .id(entity.getId())
                .repoKey(entity.getRepoKey())
                .repoUrl(entity.getRepoUrl())
                .defaultBranch(entity.getDefaultBranch())
                .activeCommitSha(entity.getActiveCommitSha())
                .snapshotObject(entity.getSnapshotObject())
                .indexedFileCount(entity.getIndexedFileCount())
                .indexedChunkCount(entity.getIndexedChunkCount())
                .status(entity.getStatus())
                .lastError(entity.getLastError())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .build();
    }

    private IndexJobVO toJobVO(IndexJob entity, String repoKey) {
        return IndexJobVO.builder()
                .jobId(entity.getJobId())
                .repoId(entity.getRepoId())
                .repoKey(repoKey)
                .targetRef(entity.getTargetRef())
                .commitSha(entity.getCommitSha())
                .stage(entity.getStage())
                .progress(entity.getProgress())
                .message(entity.getMessage())
                .startedAt(entity.getStartedAt())
                .finishedAt(entity.getFinishedAt())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .build();
    }

    private CodeSymbolVO toSymbolVO(CodeSymbol entity) {
        return CodeSymbolVO.builder()
                .id(entity.getId())
                .pointId(entity.getPointId())
                .repoId(entity.getRepoId())
                .commitSha(entity.getCommitSha())
                .filePath(entity.getFilePath())
                .language(entity.getLanguage())
                .symbolType(entity.getSymbolType())
                .symbolName(entity.getSymbolName())
                .qualifiedName(entity.getQualifiedName())
                .signature(entity.getSignature())
                .annotations(parseJsonStringList(entity.getAnnotations()))
                .calledSymbols(parseJsonStringList(entity.getCalledSymbols()))
                .startLine(entity.getStartLine())
                .endLine(entity.getEndLine())
                .content(entity.getContent())
                .build();
    }

    private List<String> parseJsonStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, STRING_LIST_TYPE);
        } catch (Exception ex) {
            return List.of();
        }
    }

    private String normalizeOptionalFilter(String raw) {
        return (raw == null || raw.isBlank()) ? null : raw.trim();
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

    private record EnqueueOutcome(
            Long repoId,
            String repoKey,
            String repoUrl,
            String branch,
            String commitSha,
            String jobId,
            String stage,
            int progress,
            boolean alreadyIndexed,
            boolean reusedUpgradedInFlight
    ) {
    }
}

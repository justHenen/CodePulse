package com.codepulse.service.review;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.codepulse.dto.IndexJobEvent;
import com.codepulse.dto.PrReviewContextVO;
import com.codepulse.dto.PrReviewDetailVO;
import com.codepulse.dto.PrReviewFindingVO;
import com.codepulse.dto.PrReviewSummaryVO;
import com.codepulse.dto.SubmitPrReviewRequest;
import com.codepulse.entity.PipelineTrace;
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
import com.codepulse.service.git.CodeHostingProvider;
import com.codepulse.service.git.CodeHostingProviderRegistry;
import com.codepulse.service.index.RepoIndexPipelineService;
import com.codepulse.service.qa.LlmChatService;
import com.codepulse.service.queue.JobLeaseHeartbeatManager;
import com.codepulse.service.queue.JobQueueWakeupPublisher;
import com.codepulse.service.queue.StaleFenceTokenException;
import com.codepulse.service.security.RateLimitAndQuotaService;
import com.codepulse.service.security.RedisMutexLock;
import com.codepulse.service.trace.PipelineTraceService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 上下文增强型远程 PR 异步智能 Code Review 编排应用服务（基于 MySQL 租约队列 + Fencing Token CAS）。
 * <p>
 * 完整主线闭环：
 * <ol>
 *     <li>提交侧：白名单防 SSRF 校验 → 短提交锁幂等复用进行中任务（零消耗续接自动按 {@code quotaDate} 退额）
 *         → 短事务持久化 {@code QUEUED}（零双写窗口）→ 锁在提交后释放 → 广播唤醒并返回 {@code 202 Accepted}；</li>
 *     <li>消费侧：租约心跳 + 硬超时护航 → 拉取 Diff → 按目标 {@code baseCommitSha} 复用或自动构建隔离索引（不回退较新生效版本）
 *         → 若同 {@code headCommitSha + indexedCommitSha} 已有完成报告则 CAS 完结并按 {@code quota_date} 退还额度
 *         → 混合检索调用链上下文 → 多步 Tool Calling Agent 审查 → 终态 CAS 落库与 SSE 推送。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PrReviewService {

    private static final String SUBMIT_LOCK_KEY_PREFIX = "codepulse:lock:submit-pr:";
    private static final Duration SUBMIT_LOCK_WAIT = Duration.ofSeconds(3);
    private static final Duration SUBMIT_LOCK_TTL = Duration.ofSeconds(10);

    private static final TypeReference<List<PrReviewFindingVO>> FINDINGS_TYPE = new TypeReference<>() {
    };
    private static final TypeReference<List<PrReviewContextVO>> CONTEXTS_TYPE = new TypeReference<>() {
    };

    private final CodeHostingProviderRegistry hostingProviderRegistry;
    private final UnifiedDiffParser unifiedDiffParser;
    private final PrContextEnricher prContextEnricher;
    private final PrReviewToolExecutor prReviewToolExecutor;
    private final PrReviewEngine prReviewEngine;
    private final PrReportMarkdownRenderer markdownRenderer;
    private final RepoIndexPipelineService repoIndexPipelineService;
    private final JobQueueWakeupPublisher wakeupPublisher;
    private final JobLeaseHeartbeatManager heartbeatManager;
    private final TaskEventService taskEventService;
    private final RedisMutexLock redisMutexLock;
    private final RateLimitAndQuotaService rateLimitAndQuotaService;
    private final RepoProjectMapper repoProjectMapper;
    private final CodeSymbolMapper codeSymbolMapper;
    private final PrReviewRecordMapper prReviewRecordMapper;
    private final TransactionTemplate transactionTemplate;
    private final PipelineTraceService pipelineTraceService;
    private final LlmChatService llmChatService;
    private final ObjectMapper objectMapper;

    /**
     * 提交远程 PR 异步智能 Code Review 任务。
     *
     * @param request PR 审查请求参数
     * @return 已持久化入队或复用中的 PR 审查任务详情
     */
    public PrReviewDetailVO submitAsyncReview(SubmitPrReviewRequest request) {
        CodeHostingProviderRegistry.ResolvedPr resolved = hostingProviderRegistry.resolveForPrUrl(request.getPrUrl());
        CodeHostingProvider.ParsedPrRef parsedPr = resolved.pr();

        AuthPrincipal currentUser = AuthContext.get();
        Long submitterUserId = currentUser != null ? currentUser.userId() : null;
        String quotaDate = AuthContext.getQuotaDate();

        // 若显式传入 repoId，在入队前立即校验归属关系，防止跨库绑定
        RepoProject linkedRepo = resolveLinkedRepository(parsedPr.repoKey(), request.getRepoId());

        String submitLockKey = SUBMIT_LOCK_KEY_PREFIX + parsedPr.repoKey() + ":" + parsedPr.prNumber();
        RedisMutexLock.LockHandle lockHandle = null;
        PrReviewRecord recordToReturn;
        boolean reusedInFlight = false;

        try {
            lockHandle = redisMutexLock.tryLock(submitLockKey, SUBMIT_LOCK_WAIT, SUBMIT_LOCK_TTL);
            if (lockHandle == null) {
                throw new BusinessException(409, "PR #" + parsedPr.prNumber() + " 正在受理提交中，请勿重复点击");
            }

            SubmitDecision decision = transactionTemplate.execute(status -> {
                PrReviewRecord active = prReviewRecordMapper.selectOne(new LambdaQueryWrapper<PrReviewRecord>()
                        .eq(PrReviewRecord::getRepoKey, parsedPr.repoKey())
                        .eq(PrReviewRecord::getPrNumber, parsedPr.prNumber())
                        .notIn(PrReviewRecord::getStatus, "COMPLETED", "FAILED")
                        .orderByDesc(PrReviewRecord::getId)
                        .last("LIMIT 1"));
                if (active != null) {
                    log.info("PR 审查提交命中幂等复用进行中任务: repoKey={}, pr=#{}, reviewId={}, status={}",
                            parsedPr.repoKey(), parsedPr.prNumber(), active.getReviewId(), active.getStatus());
                    return new SubmitDecision(active, true);
                }

                String reviewId = "prrev-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                // queuedAt 交由 MySQL DEFAULT CURRENT_TIMESTAMP 填充，严格统一数据库服务端时钟防跨节点漂移
                PrReviewRecord initialRecord = PrReviewRecord.builder()
                        .reviewId(reviewId)
                        .repoId(linkedRepo != null ? linkedRepo.getId() : null)
                        .repoKey(parsedPr.repoKey())
                        .prNumber(parsedPr.prNumber())
                        .prUrl(parsedPr.canonicalPrUrl())
                        .prTitle("")
                        .prAuthor("")
                        .baseBranch("")
                        .headBranch("")
                        .baseCommitSha("")
                        .headCommitSha("")
                        .indexedCommitSha(linkedRepo != null && linkedRepo.getActiveCommitSha() != null
                                ? linkedRepo.getActiveCommitSha() : "")
                        .forceReview(request.isForce())
                        .submitterUserId(submitterUserId)
                        .quotaDate(quotaDate == null ? "" : quotaDate)
                        .contextMode("PENDING")
                        .cacheHit(false)
                        .reusedFromReviewId("")
                        .riskLevel("LOW")
                        .changedFileCount(0)
                        .addedLines(0)
                        .deletedLines(0)
                        .contextItemCount(0)
                        .p0Count(0)
                        .p1Count(0)
                        .p2Count(0)
                        .status("QUEUED")
                        .workerId("")
                        .fenceToken(0L)
                        .attemptCount(0)
                        .summary("审查任务已持久化入队，等待 Worker 抢占执行...")
                        .findingsJson("[]")
                        .contextsJson("[]")
                        .reportObject("")
                        .reportMarkdown("")
                        .reviewCostMs(0L)
                        .build();
                prReviewRecordMapper.insert(initialRecord);
                return new SubmitDecision(initialRecord, false);
            });

            if (decision == null || decision.record() == null) {
                throw new BusinessException(500, "创建 PR 审查任务失败");
            }
            recordToReturn = decision.record();
            reusedInFlight = decision.reusedInFlight();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(503, "受理 PR 审查请求被中断，请稍后重试");
        } finally {
            // 严格在数据库事务提交后释放短提交锁
            redisMutexLock.unlock(lockHandle);
        }

        if (reusedInFlight) {
            rateLimitAndQuotaService.refundDailyAiQuota(submitterUserId, quotaDate);
            return toDetailVO(
                    recordToReturn,
                    parseJsonList(recordToReturn.getFindingsJson(), FINDINGS_TYPE),
                    parseJsonList(recordToReturn.getContextsJson(), CONTEXTS_TYPE)
            );
        }

        publishReviewProgress(recordToReturn.getReviewId(), recordToReturn.getRepoId(), parsedPr.repoKey(), "",
                "QUEUED", 5, "审查任务已持久化入队，等待 Worker 抢占执行...");
        wakeupPublisher.notifyPrReviewQueued();
        return toDetailVO(recordToReturn, List.of(), List.of());
    }

    /**
     * 订阅指定 PR 异步审查任务的 SSE 实时进度流，建连即返回数据库最新快照防止首屏空等。
     */
    public SseEmitter subscribeReviewEvents(String reviewId) {
        PrReviewRecord record = findRecordOrThrow(reviewId);
        IndexJobEvent snapshot = IndexJobEvent.builder()
                .jobId(record.getReviewId())
                .repoId(record.getRepoId())
                .repoKey(record.getRepoKey())
                .commitSha(record.getIndexedCommitSha() != null ? record.getIndexedCommitSha() : "")
                .stage(record.getStatus())
                .progress(progressForStatus(record.getStatus()))
                .message(record.getSummary())
                .timestamp(OffsetDateTime.now().toString())
                .build();
        return taskEventService.subscribe(record.getReviewId(), snapshot);
    }

    /**
     * 执行已被租约队列抢占（持有 {@code workerId + fenceToken + leaseUntil}）的 PR 异步审查任务。
     *
     * @param claimedRecord 已认领的审查任务快照
     */
    public void executeClaimedReview(PrReviewRecord claimedRecord) {
        if (claimedRecord == null || claimedRecord.getReviewId() == null || claimedRecord.getReviewId().isBlank()) {
            log.warn("忽略缺少 reviewId 的非法 PR 审查任务");
            return;
        }
        String reviewId = claimedRecord.getReviewId().trim();
        long fenceToken = claimedRecord.getFenceToken() == null ? 0L : claimedRecord.getFenceToken();
        String workerId = claimedRecord.getWorkerId() == null ? "" : claimedRecord.getWorkerId();

        JobLeaseHeartbeatManager.LeaseHandle leaseHandle = heartbeatManager.registerPrReviewLease(
                reviewId,
                claimedRecord.getRepoId(),
                claimedRecord.getRepoKey(),
                claimedRecord.getIndexedCommitSha(),
                workerId,
                fenceToken,
                Thread.currentThread());
        try {
            executeReviewPipeline(claimedRecord, fenceToken, leaseHandle);
        } finally {
            heartbeatManager.unregister(leaseHandle);
        }
    }

    private void executeReviewPipeline(PrReviewRecord claimedRecord,
                                       long fenceToken,
                                       JobLeaseHeartbeatManager.LeaseHandle leaseHandle) {
        long startNanos = System.nanoTime();
        String reviewId = claimedRecord.getReviewId().trim();
        boolean forceReview = Boolean.TRUE.equals(claimedRecord.getForceReview());

        String repoKey = claimedRecord.getRepoKey();
        Long repoId = claimedRecord.getRepoId();
        String indexedCommit = "";

        try {
            leaseHandle.ensureHealthyOrThrow();

            CodeHostingProviderRegistry.ResolvedPr resolved = hostingProviderRegistry.resolveForPrUrl(claimedRecord.getPrUrl());
            CodeHostingProvider provider = resolved.provider();
            CodeHostingProvider.ParsedPrRef parsedPr = resolved.pr();
            repoKey = parsedPr.repoKey();

            // 1. 拉取远程 PR 元信息与 Diff
            updateStatusAndPublishWithCas(reviewId, fenceToken, repoId, repoKey, "", "FETCHING_PR", 15,
                    "正在通过托管平台客户端拉取远程 PR 元信息与 Unified Diff...");
            GitHubPrClient.GitHubPrData prData = provider.fetchPullRequest(parsedPr);
            if (prData.files().isEmpty()) {
                throw new BusinessException(400, "该 PR 未包含任何可审查的变更文件");
            }
            List<UnifiedDiffParser.ParsedDiffFile> diffFiles = unifiedDiffParser.parseFiles(prData.files());

            leaseHandle.ensureHealthyOrThrow();

            // 2. 按 PR 的 baseCommitSha 复用或自动构建隔离 AST 索引（仓库已有较新生效版本时不回退 active_commit_sha）
            RepoProject linkedRepo = resolveLinkedRepository(parsedPr.repoKey(), claimedRecord.getRepoId());
            String desiredCommit = prData.baseCommitSha() == null ? "" : prData.baseCommitSha().trim();
            if (isCommitIndexReady(linkedRepo, desiredCommit)) {
                repoId = linkedRepo.getId();
                indexedCommit = !desiredCommit.isBlank() ? desiredCommit : linkedRepo.getActiveCommitSha();
                updateStatusAndPublishWithCas(reviewId, fenceToken, repoId, repoKey, indexedCommit, "INDEXING", 45,
                        "目标 Commit 索引已就绪，直接复用既有 AST 符号与 Qdrant 向量索引...");
            } else {
                updateStatusAndPublishWithCas(reviewId, fenceToken, repoId, repoKey, desiredCommit, "INDEXING", 30,
                        "目标 Commit 尚未建立索引，正在自动执行浅克隆、JavaParser AST 解析与增量向量化...");
                try {
                    RepoIndexPipelineService.EnsuredIndexResult ensured = repoIndexPipelineService.ensureRepositoryIndexed(
                            parsedPr.canonicalRepoUrl(), parsedPr.repoKey(), prData.baseBranch(), desiredCommit);
                    if (ensured != null && ensured.repo() != null
                            && ensured.indexedCommitSha() != null && !ensured.indexedCommitSha().isBlank()) {
                        linkedRepo = ensured.repo();
                        repoId = ensured.repo().getId();
                        indexedCommit = ensured.indexedCommitSha();
                    }
                } catch (StaleFenceTokenException staleEx) {
                    throw staleEx;
                } catch (Exception indexEx) {
                    log.warn("PR 审查自动触发仓库索引失败，将优雅降级至 DIFF_ONLY 或历史索引模式: reviewId={}, repoKey={}, reason={}",
                            reviewId, repoKey, indexEx.getMessage());
                }
            }

            leaseHandle.ensureHealthyOrThrow();

            // 2.5 消费端 Head Commit 级幂等复用：终态 CAS=1 后才按原 quota_date 精确退还每日 AI 额度（最多退一次）
            if (!forceReview && prData.headCommitSha() != null && !prData.headCommitSha().isBlank()) {
                PrReviewRecord reusable = findReusableCompletedReview(
                        reviewId, parsedPr.repoKey(), parsedPr.prNumber(), prData.headCommitSha(), indexedCommit);
                if (reusable != null) {
                    long costMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
                    boolean transitioned = completeByReusingPreviousWithCas(reviewId, fenceToken, reusable, costMs);
                    if (!transitioned) {
                        throw new StaleFenceTokenException("PR 缓存复用终态 CAS 失败: reviewId=" + reviewId);
                    }
                    // 仅在终态 CAS 成功后按入队固化的 quotaDate 退额，彻底杜绝跨零点退错天与重试双退
                    rateLimitAndQuotaService.refundDailyAiQuota(
                            claimedRecord.getSubmitterUserId(), claimedRecord.getQuotaDate());

                    String reuseMsg = String.format("命中同提交历史报告幂等复用（%s 风险，P0:%d / P1:%d / P2:%d，零模型消耗）",
                            reusable.getRiskLevel(), reusable.getP0Count(), reusable.getP1Count(), reusable.getP2Count());
                    publishReviewProgress(reviewId, reusable.getRepoId(), repoKey, reusable.getIndexedCommitSha(),
                            "COMPLETED", 100, reuseMsg);
                    log.info("PR 异步审查命中历史完成报告零消耗复用: reviewId={}, reusedFrom={}, headCommit={}",
                            reviewId, reusable.getReviewId(), prData.headCommitSha());
                    return;
                }
            }

            // 3. 按精确 indexedCommit 召回调用方、被调用方与关联配置上下文（支持仓库生效版本较新而 PR 基线较旧）
            updateStatusAndPublishWithCas(reviewId, fenceToken, repoId, repoKey, indexedCommit, "RETRIEVING", 60,
                    "正在执行 Diff 关联符号与 Qdrant 混合检索，召回调用链与配置上下文...");
            PrContextEnricher.EnrichedPrContext enrichedContext = prContextEnricher.enrich(
                    prData, diffFiles, linkedRepo, indexedCommit);
            repoId = enrichedContext.repoId();
            indexedCommit = enrichedContext.indexedCommitSha();
            List<PrReviewContextVO> finalContextVOs = new ArrayList<>(enrichedContext.items().stream()
                    .map(this::toContextVO)
                    .toList());

            leaseHandle.ensureHealthyOrThrow();

            // 4. 启动 PR Review Agent（已索引仓库启用 LangChain4j 多步 Tool Calling 循环）
            updateStatusAndPublishWithCas(reviewId, fenceToken, repoId, repoKey, indexedCommit, "REVIEWING", 75,
                    "上下文就绪，PR Review Agent 正在执行多步工具调用与四维度深度缺陷审查...");
            PrReviewEngine.ReviewEngineResult reviewResult;
            if ("CONTEXT_ENHANCED".equals(enrichedContext.contextMode())
                    && enrichedContext.repoId() != null
                    && indexedCommit != null && !indexedCommit.isBlank()) {
                PrReviewToolExecutor.AgentToolSession session = prReviewToolExecutor.openRepositorySession(
                        enrichedContext.repoId(), indexedCommit, diffFiles);
                reviewResult = prReviewEngine.reviewWithAgent(prData, diffFiles, enrichedContext, prReviewToolExecutor, session);
                Set<String> existingCitations = finalContextVOs.stream()
                        .map(PrReviewContextVO::getCitationTag)
                        .collect(Collectors.toSet());
                for (PrContextEnricher.ReviewContextItem discovered : session.getDiscoveredContexts()) {
                    if (existingCitations.add(discovered.citationTag())) {
                        finalContextVOs.add(toContextVO(discovered));
                    }
                }
            } else {
                reviewResult = prReviewEngine.review(prData, diffFiles, enrichedContext);
            }

            leaseHandle.ensureHealthyOrThrow();

            // 5. 生成 Markdown 审查报告并带 Fencing Token CAS 短事务落库终态
            long costMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
            String markdown = markdownRenderer.render(reviewId, prData, enrichedContext, reviewResult, finalContextVOs, costMs);
            String findingsJson = writeJsonQuietly(reviewResult.findings());
            String contextsJson = writeJsonQuietly(finalContextVOs);
            final Long finalRepoId = enrichedContext.repoId();
            final String finalCommit = truncate(indexedCommit, 64);

            Integer updatedRows = transactionTemplate.execute(status -> prReviewRecordMapper.update(null,
                    new LambdaUpdateWrapper<PrReviewRecord>()
                            .eq(PrReviewRecord::getReviewId, reviewId)
                            .eq(PrReviewRecord::getFenceToken, fenceToken)
                            .notIn(PrReviewRecord::getStatus, "COMPLETED", "FAILED")
                            .set(PrReviewRecord::getRepoId, finalRepoId)
                            .set(PrReviewRecord::getPrTitle, truncate(prData.title(), 512))
                            .set(PrReviewRecord::getPrAuthor, truncate(prData.author(), 128))
                            .set(PrReviewRecord::getBaseBranch, truncate(prData.baseBranch(), 128))
                            .set(PrReviewRecord::getHeadBranch, truncate(prData.headBranch(), 128))
                            .set(PrReviewRecord::getBaseCommitSha, truncate(prData.baseCommitSha(), 64))
                            .set(PrReviewRecord::getHeadCommitSha, truncate(prData.headCommitSha(), 64))
                            .set(PrReviewRecord::getIndexedCommitSha, finalCommit)
                            .set(PrReviewRecord::getContextMode, enrichedContext.contextMode())
                            .set(PrReviewRecord::getCacheHit, false)
                            .set(PrReviewRecord::getReusedFromReviewId, "")
                            .set(PrReviewRecord::getRiskLevel, reviewResult.riskLevel())
                            .set(PrReviewRecord::getChangedFileCount, prData.changedFileCount())
                            .set(PrReviewRecord::getAddedLines, prData.additions())
                            .set(PrReviewRecord::getDeletedLines, prData.deletions())
                            .set(PrReviewRecord::getContextItemCount, finalContextVOs.size())
                            .set(PrReviewRecord::getP0Count, reviewResult.p0Count())
                            .set(PrReviewRecord::getP1Count, reviewResult.p1Count())
                            .set(PrReviewRecord::getP2Count, reviewResult.p2Count())
                            .set(PrReviewRecord::getStatus, "COMPLETED")
                            .set(PrReviewRecord::getLeaseUntil, null)
                            .set(PrReviewRecord::getSummary, truncate(reviewResult.summary(), 2000))
                            .set(PrReviewRecord::getFindingsJson, findingsJson)
                            .set(PrReviewRecord::getContextsJson, contextsJson)
                            .set(PrReviewRecord::getReportMarkdown, markdown)
                            .set(PrReviewRecord::getReviewCostMs, costMs)
                            .set(PrReviewRecord::getUpdatedAt, LocalDateTime.now())));

            if (updatedRows == null || updatedRows <= 0) {
                throw new StaleFenceTokenException("PR 审查终态 CAS 写入返回 0 行（围栏失效）: reviewId=" + reviewId);
            }

            // 6. 异步记录全链路 PR 审查 Trace 并推送终态 SSE 事件
            pipelineTraceService.recordAsync(PipelineTrace.builder()
                    .traceId(pipelineTraceService.nextTraceId())
                    .scene("PR_REVIEW")
                    .repoId(finalRepoId)
                    .repoKey(parsedPr.repoKey())
                    .commitSha(finalCommit)
                    .question(truncate(parsedPr.canonicalPrUrl(), 1000))
                    .rewrittenQuery(truncate(prData.title(), 1000))
                    .intentType("PR_REVIEW")
                    .fastModelUsed("")
                    .chatModelUsed(llmChatService.getChatModelName())
                    .cacheHit(false)
                    .refused(false)
                    .llmCalled(true)
                    .vectorHits(finalContextVOs.size())
                    .keywordHits(prData.changedFileCount())
                    .fusedCandidates(finalContextVOs.size())
                    .rerankedCount(reviewResult.findings().size())
                    .maxRerankScore(1.0d)
                    .topScoresJson("[]")
                    .totalCostMs(costMs)
                    .llmCostMs(costMs)
                    .status("SUCCESS")
                    .errorMessage("")
                    .build());

            String doneMsg = String.format("审查完成：%s 风险（P0:%d / P1:%d / P2:%d，耗时 %dms）",
                    reviewResult.riskLevel(), reviewResult.p0Count(), reviewResult.p1Count(), reviewResult.p2Count(), costMs);
            publishReviewProgress(reviewId, finalRepoId, repoKey, finalCommit, "COMPLETED", 100, doneMsg);

            log.info("PR 异步智能 Code Review 完成: reviewId={}, repoKey={}, pr=#{}, mode={}, agentSteps={}, P0/P1/P2={}/{}/{}, cost={}ms",
                    reviewId, repoKey, parsedPr.prNumber(), enrichedContext.contextMode(),
                    reviewResult.agentSteps(), reviewResult.p0Count(), reviewResult.p1Count(), reviewResult.p2Count(), costMs);
        } catch (StaleFenceTokenException staleEx) {
            log.warn("PR 审查 Worker 检测到围栏失效/租约丢失，已安全退出: reviewId={}, reason={}",
                    reviewId, staleEx.getMessage());
        } catch (Throwable ex) {
            if (leaseHandle.isLost()) {
                log.warn("PR 审查 Worker 捕获异常时租约已失效/硬超时，静默退出避免竞态覆写: reviewId={}, reason={}",
                        reviewId, ex.getMessage());
                return;
            }
            log.error("PR 异步智能 Code Review 失败: reviewId={}, repoKey={}", reviewId, repoKey, ex);
            String errMsg = ex instanceof BusinessException bex
                    ? bex.getMessage()
                    : (ex.getMessage() != null && !ex.getMessage().isBlank() ? ex.getMessage() : "PR 异步审查执行异常");
            markReviewFailedWithCas(reviewId, fenceToken, repoKey, repoId, indexedCommit, truncate(errMsg, 500));
        }
    }

    private PrReviewRecord findReusableCompletedReview(String currentReviewId,
                                                       String repoKey,
                                                       int prNumber,
                                                       String headCommitSha,
                                                       String indexedCommitSha) {
        String normalizedIndexed = indexedCommitSha == null ? "" : indexedCommitSha.trim();
        return prReviewRecordMapper.selectOne(new LambdaQueryWrapper<PrReviewRecord>()
                .eq(PrReviewRecord::getRepoKey, repoKey)
                .eq(PrReviewRecord::getPrNumber, prNumber)
                .eq(PrReviewRecord::getHeadCommitSha, headCommitSha.trim())
                .eq(PrReviewRecord::getIndexedCommitSha, normalizedIndexed)
                .eq(PrReviewRecord::getStatus, "COMPLETED")
                .ne(PrReviewRecord::getReviewId, currentReviewId)
                .orderByDesc(PrReviewRecord::getId)
                .last("LIMIT 1"));
    }

    private boolean completeByReusingPreviousWithCas(String targetReviewId,
                                                     long fenceToken,
                                                     PrReviewRecord source,
                                                     long costMs) {
        String originReviewId = (source.getReusedFromReviewId() != null && !source.getReusedFromReviewId().isBlank())
                ? source.getReusedFromReviewId()
                : source.getReviewId();
        Integer rows = transactionTemplate.execute(status -> prReviewRecordMapper.update(null,
                new LambdaUpdateWrapper<PrReviewRecord>()
                        .eq(PrReviewRecord::getReviewId, targetReviewId)
                        .eq(PrReviewRecord::getFenceToken, fenceToken)
                        .notIn(PrReviewRecord::getStatus, "COMPLETED", "FAILED")
                        .set(PrReviewRecord::getRepoId, source.getRepoId())
                        .set(PrReviewRecord::getPrTitle, source.getPrTitle())
                        .set(PrReviewRecord::getPrAuthor, source.getPrAuthor())
                        .set(PrReviewRecord::getBaseBranch, source.getBaseBranch())
                        .set(PrReviewRecord::getHeadBranch, source.getHeadBranch())
                        .set(PrReviewRecord::getBaseCommitSha, source.getBaseCommitSha())
                        .set(PrReviewRecord::getHeadCommitSha, source.getHeadCommitSha())
                        .set(PrReviewRecord::getIndexedCommitSha, source.getIndexedCommitSha())
                        .set(PrReviewRecord::getContextMode, source.getContextMode())
                        .set(PrReviewRecord::getCacheHit, true)
                        .set(PrReviewRecord::getReusedFromReviewId, truncate(originReviewId, 64))
                        .set(PrReviewRecord::getRiskLevel, source.getRiskLevel())
                        .set(PrReviewRecord::getChangedFileCount, source.getChangedFileCount())
                        .set(PrReviewRecord::getAddedLines, source.getAddedLines())
                        .set(PrReviewRecord::getDeletedLines, source.getDeletedLines())
                        .set(PrReviewRecord::getContextItemCount, source.getContextItemCount())
                        .set(PrReviewRecord::getP0Count, source.getP0Count())
                        .set(PrReviewRecord::getP1Count, source.getP1Count())
                        .set(PrReviewRecord::getP2Count, source.getP2Count())
                        .set(PrReviewRecord::getStatus, "COMPLETED")
                        .set(PrReviewRecord::getLeaseUntil, null)
                        .set(PrReviewRecord::getSummary, source.getSummary())
                        .set(PrReviewRecord::getFindingsJson, source.getFindingsJson())
                        .set(PrReviewRecord::getContextsJson, source.getContextsJson())
                        .set(PrReviewRecord::getReportMarkdown, source.getReportMarkdown())
                        .set(PrReviewRecord::getReviewCostMs, costMs)
                        .set(PrReviewRecord::getUpdatedAt, LocalDateTime.now())));
        return rows != null && rows > 0;
    }

    /**
     * 查询历史 PR 智能审查记录列表（按创建时间倒序，最多返回最近 50 条）。
     */
    public List<PrReviewSummaryVO> listReviews(String repoKey) {
        LambdaQueryWrapper<PrReviewRecord> wrapper = new LambdaQueryWrapper<PrReviewRecord>()
                .orderByDesc(PrReviewRecord::getId)
                .last("LIMIT 50");
        if (repoKey != null && !repoKey.isBlank()) {
            wrapper.eq(PrReviewRecord::getRepoKey, repoKey.trim().toLowerCase(Locale.ROOT));
        }
        return prReviewRecordMapper.selectList(wrapper).stream()
                .map(this::toSummaryVO)
                .toList();
    }

    /**
     * 查询单次 PR 审查完整报告详情。
     */
    public PrReviewDetailVO getReviewDetail(String reviewId) {
        PrReviewRecord record = findRecordOrThrow(reviewId);
        List<PrReviewFindingVO> findings = parseJsonList(record.getFindingsJson(), FINDINGS_TYPE);
        List<PrReviewContextVO> contexts = parseJsonList(record.getContextsJson(), CONTEXTS_TYPE);
        return toDetailVO(record, findings, contexts);
    }

    /**
     * 下载指定 PR 审查的 Markdown 报告（直接从 MySQL 持久化报告正文中导出）。
     */
    public ReportDownloadPayload downloadReport(String reviewId) {
        PrReviewRecord record = findRecordOrThrow(reviewId);
        String fileName = "codepulse-pr-review-"
                + record.getRepoKey().replace('/', '-')
                + "-pr" + record.getPrNumber()
                + "-" + record.getReviewId() + ".md";

        String status = record.getStatus() == null ? "" : record.getStatus();
        String markdown = record.getReportMarkdown();
        if ("FAILED".equalsIgnoreCase(status)) {
            throw new BusinessException(400, "该 PR 审查执行失败，未生成 Markdown 报告");
        }
        if (!"COMPLETED".equalsIgnoreCase(status) || markdown == null || markdown.isBlank()) {
            throw new BusinessException(409, "Markdown 报告尚未生成（当前状态：" + (status.isBlank() ? "处理中" : status) + "），请等待审查完成后再下载");
        }
        return new ReportDownloadPayload(fileName, "DATABASE", markdown);
    }

    private boolean isCommitIndexReady(RepoProject repo, String targetBaseCommitSha) {
        if (repo == null || repo.getId() == null) {
            return false;
        }
        String activeSha = repo.getActiveCommitSha();
        if (targetBaseCommitSha == null || targetBaseCommitSha.isBlank()) {
            return RepoStatus.READY.name().equals(repo.getStatus())
                    && activeSha != null && !activeSha.isBlank();
        }
        if (RepoStatus.READY.name().equals(repo.getStatus()) && targetBaseCommitSha.equals(activeSha)) {
            return true;
        }
        return codeSymbolMapper.countByRepoAndCommit(repo.getId(), targetBaseCommitSha) > 0;
    }

    private void updateStatusAndPublishWithCas(String reviewId,
                                               long fenceToken,
                                               Long repoId,
                                               String repoKey,
                                               String commitSha,
                                               String status,
                                               int progress,
                                               String message) {
        Integer rows = transactionTemplate.execute(tx -> prReviewRecordMapper.updateStatusWithFence(
                reviewId, fenceToken, status, truncate(message, 2000)));
        if (rows == null || rows <= 0) {
            throw new StaleFenceTokenException("PR 审查状态推进围栏失效: reviewId=" + reviewId + ", status=" + status);
        }
        publishReviewProgress(reviewId, repoId, repoKey, commitSha, status, progress, message);
    }

    private void markReviewFailedWithCas(String reviewId,
                                         long fenceToken,
                                         String repoKey,
                                         Long repoId,
                                         String commitSha,
                                         String errorMessage) {
        Integer rows = transactionTemplate.execute(tx -> prReviewRecordMapper.markFailedWithFence(
                reviewId, fenceToken, truncate(errorMessage, 2000)));
        if (rows != null && rows > 0) {
            publishReviewProgress(reviewId, repoId, repoKey, commitSha, "FAILED", 100, errorMessage);
        }
    }

    private void publishReviewProgress(String reviewId,
                                       Long repoId,
                                       String repoKey,
                                       String commitSha,
                                       String stage,
                                       int progress,
                                       String message) {
        taskEventService.publish(IndexJobEvent.builder()
                .jobId(reviewId)
                .repoId(repoId)
                .repoKey(repoKey)
                .commitSha(commitSha == null ? "" : commitSha)
                .stage(stage)
                .progress(progress)
                .message(message)
                .timestamp(OffsetDateTime.now().toString())
                .build());
    }

    private int progressForStatus(String status) {
        if (status == null) {
            return 0;
        }
        return switch (status) {
            case "QUEUED" -> 5;
            case "FETCHING_PR" -> 15;
            case "INDEXING" -> 35;
            case "RETRIEVING" -> 60;
            case "REVIEWING" -> 75;
            case "COMPLETED", "FAILED" -> 100;
            default -> 10;
        };
    }

    private PrReviewContextVO toContextVO(PrContextEnricher.ReviewContextItem c) {
        return PrReviewContextVO.builder()
                .relationType(c.relationType())
                .reason(c.reason())
                .filePath(c.filePath())
                .language(c.language())
                .symbolType(c.symbolType())
                .symbolName(c.symbolName())
                .qualifiedName(c.qualifiedName())
                .startLine(c.startLine())
                .endLine(c.endLine())
                .citationTag(c.citationTag())
                .build();
    }

    private RepoProject resolveLinkedRepository(String prRepoKey, Long explicitRepoId) {
        if (explicitRepoId != null) {
            RepoProject repo = repoProjectMapper.selectById(explicitRepoId);
            if (repo == null) {
                throw new BusinessException(404, "未找到指定的关联仓库: repoId=" + explicitRepoId);
            }
            if (!prRepoKey.equalsIgnoreCase(repo.getRepoKey())) {
                throw new BusinessException(400, "指定仓库 (" + repo.getRepoKey()
                        + ") 与目标 PR 所属仓库 (" + prRepoKey + ") 不一致，拒绝跨库上下文关联");
            }
            return repo;
        }
        return repoProjectMapper.selectOne(new LambdaQueryWrapper<RepoProject>()
                .eq(RepoProject::getRepoKey, prRepoKey));
    }

    private PrReviewRecord findRecordOrThrow(String reviewId) {
        if (reviewId == null || reviewId.isBlank()) {
            throw new BusinessException(400, "reviewId 不能为空");
        }
        PrReviewRecord record = prReviewRecordMapper.selectOne(new LambdaQueryWrapper<PrReviewRecord>()
                .eq(PrReviewRecord::getReviewId, reviewId.trim()));
        if (record == null) {
            throw new BusinessException(404, "未找到指定 PR 审查记录: " + reviewId);
        }
        return record;
    }

    private PrReviewSummaryVO toSummaryVO(PrReviewRecord r) {
        return PrReviewSummaryVO.builder()
                .reviewId(r.getReviewId())
                .repoId(r.getRepoId())
                .repoKey(r.getRepoKey())
                .prNumber(r.getPrNumber())
                .prUrl(r.getPrUrl())
                .prTitle(r.getPrTitle())
                .prAuthor(r.getPrAuthor())
                .contextMode(r.getContextMode())
                .cacheHit(Boolean.TRUE.equals(r.getCacheHit()))
                .reusedFromReviewId(r.getReusedFromReviewId() == null ? "" : r.getReusedFromReviewId())
                .riskLevel(r.getRiskLevel())
                .changedFileCount(r.getChangedFileCount())
                .addedLines(r.getAddedLines())
                .deletedLines(r.getDeletedLines())
                .contextItemCount(r.getContextItemCount())
                .p0Count(r.getP0Count())
                .p1Count(r.getP1Count())
                .p2Count(r.getP2Count())
                .status(r.getStatus())
                .summary(r.getSummary())
                .reportObject(r.getReportObject())
                .reportDownloadUrl("/api/pr-reviews/" + r.getReviewId() + "/report")
                .reviewCostMs(r.getReviewCostMs())
                .createdAt(r.getCreatedAt())
                .build();
    }

    private PrReviewDetailVO toDetailVO(PrReviewRecord r,
                                        List<PrReviewFindingVO> findings,
                                        List<PrReviewContextVO> contexts) {
        return PrReviewDetailVO.builder()
                .reviewId(r.getReviewId())
                .repoId(r.getRepoId())
                .repoKey(r.getRepoKey())
                .prNumber(r.getPrNumber())
                .prUrl(r.getPrUrl())
                .prTitle(r.getPrTitle())
                .prAuthor(r.getPrAuthor())
                .baseBranch(r.getBaseBranch())
                .headBranch(r.getHeadBranch())
                .baseCommitSha(r.getBaseCommitSha())
                .headCommitSha(r.getHeadCommitSha())
                .indexedCommitSha(r.getIndexedCommitSha())
                .contextMode(r.getContextMode())
                .cacheHit(Boolean.TRUE.equals(r.getCacheHit()))
                .reusedFromReviewId(r.getReusedFromReviewId() == null ? "" : r.getReusedFromReviewId())
                .riskLevel(r.getRiskLevel())
                .changedFileCount(r.getChangedFileCount())
                .addedLines(r.getAddedLines())
                .deletedLines(r.getDeletedLines())
                .contextItemCount(r.getContextItemCount())
                .p0Count(r.getP0Count())
                .p1Count(r.getP1Count())
                .p2Count(r.getP2Count())
                .status(r.getStatus())
                .summary(r.getSummary())
                .findings(findings)
                .contexts(contexts)
                .reportObject(r.getReportObject())
                .reportDownloadUrl("/api/pr-reviews/" + r.getReviewId() + "/report")
                .eventsUrl("/api/pr-reviews/" + r.getReviewId() + "/events")
                .reviewCostMs(r.getReviewCostMs())
                .createdAt(r.getCreatedAt())
                .build();
    }

    private <T> List<T> parseJsonList(String json, TypeReference<List<T>> typeRef) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, typeRef);
        } catch (Exception ex) {
            return List.of();
        }
    }

    private String writeJsonQuietly(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception ex) {
            return "[]";
        }
    }

    private String truncate(String value, int maxLen) {
        if (value == null) {
            return "";
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    private record SubmitDecision(PrReviewRecord record, boolean reusedInFlight) {
    }

    /**
     * Markdown 报告下载载荷。
     */
    public record ReportDownloadPayload(String fileName, String origin, String markdown) {
    }
}

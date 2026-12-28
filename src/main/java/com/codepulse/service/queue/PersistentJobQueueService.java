package com.codepulse.service.queue;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.entity.IndexJob;
import com.codepulse.entity.PrReviewRecord;
import com.codepulse.entity.RepoProject;
import com.codepulse.mapper.IndexJobMapper;
import com.codepulse.mapper.PrReviewRecordMapper;
import com.codepulse.mapper.RepoProjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.util.Optional;
import java.util.UUID;

/**
 * 基于 MySQL {@code FOR UPDATE SKIP LOCKED} 与 {@code READ COMMITTED} 短事务的持久化租约任务队列服务。
 * <p>
 * 关键并发保障：
 * <ul>
 *     <li>抢占事务显式使用 {@code READ COMMITTED} 隔离级别并命中 {@code (stage/status, queued_at, id)} 覆盖排序索引，
 *         无 filesort、最小化间隙锁、支持多实例并发抢占零阻塞；</li>
 *     <li>严格统一锁顺序 {@code cp_index_job → cp_repo_project}，杜绝与终态切换事务交叉死锁；</li>
 *     <li>遇到同仓库同 Commit 运行中冲突时采用 {@code queued_at} 退避延后（不消耗重试次数），彻底消除队头活锁。</li>
 * </ul>
 */
@Slf4j
@Service
public class PersistentJobQueueService {

    private final String workerId;
    private final TransactionTemplate claimTxTemplate;
    private final IndexJobMapper indexJobMapper;
    private final PrReviewRecordMapper prReviewRecordMapper;
    private final RepoProjectMapper repoProjectMapper;
    private final CodePulseProperties properties;

    public PersistentJobQueueService(PlatformTransactionManager transactionManager,
                                     IndexJobMapper indexJobMapper,
                                     PrReviewRecordMapper prReviewRecordMapper,
                                     RepoProjectMapper repoProjectMapper,
                                     CodePulseProperties properties) {
        this.workerId = buildWorkerId();
        this.claimTxTemplate = new TransactionTemplate(transactionManager);
        this.claimTxTemplate.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.claimTxTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        this.indexJobMapper = indexJobMapper;
        this.prReviewRecordMapper = prReviewRecordMapper;
        this.repoProjectMapper = repoProjectMapper;
        this.properties = properties;
    }

    /**
     * 获取当前节点全局唯一 Worker 标识。
     */
    public String getWorkerId() {
        return workerId;
    }

    /**
     * 尝试从 {@code cp_index_job} 无锁竞争抢占一条可执行仓库索引任务。
     * <p>
     * 若命中同仓库同 Commit 并发冲突，会将冲突任务自动退避延后（更新 {@code queued_at}）并继续尝试下一条（单次最多探测 3 轮）。
     *
     * @return 成功抢占并持有最新 {@code fenceToken} 的任务记录，队列空闲返回空
     */
    public Optional<IndexJob> claimNextIndexJob() {
        int maxAttempts = Math.max(1, properties.getQueue().getMaxAttempts());
        int leaseSeconds = Math.max(15, properties.getQueue().getLeaseSeconds());
        int backoffSeconds = Math.max(2, properties.getQueue().getConflictBackoffSeconds());

        for (int probe = 0; probe < 3; probe++) {
            ClaimAttempt<IndexJob> attempt = claimTxTemplate.execute(status -> {
                IndexJob candidate = indexJobMapper.selectNextClaimableForUpdate(maxAttempts);
                if (candidate == null) {
                    return ClaimAttempt.empty();
                }

                // 统一锁顺序：已持 cp_index_job 行锁 → 再锁所属 cp_repo_project 主键行校验同 Commit 运行态冲突
                if (candidate.getRepoId() != null) {
                    RepoProject repo = repoProjectMapper.selectByIdForUpdate(candidate.getRepoId());
                    if (repo != null && candidate.getCommitSha() != null && !candidate.getCommitSha().isBlank()) {
                        long conflictCount = indexJobMapper.countActiveRunningSameCommit(
                                candidate.getRepoId(), candidate.getCommitSha().trim(), candidate.getId());
                        if (conflictCount > 0) {
                            indexJobMapper.deferQueuedJob(candidate.getId(), backoffSeconds);
                            log.info("同仓库同 Commit 已有活跃索引任务，已将排队任务退避延后 {}s 避免队头活锁: jobId={}, repoId={}, commit={}",
                                    backoffSeconds, candidate.getJobId(), candidate.getRepoId(), shortSha(candidate.getCommitSha()));
                            return ClaimAttempt.deferred();
                        }
                    }
                }

                int updated = indexJobMapper.markClaimed(
                        candidate.getId(),
                        workerId,
                        leaseSeconds,
                        "已被 Worker(" + workerId + ") 认领，准备执行浅克隆与 AST 解析..."
                );
                if (updated <= 0) {
                    return ClaimAttempt.empty();
                }

                long newFence = (candidate.getFenceToken() == null ? 0L : candidate.getFenceToken()) + 1L;
                int newAttempt = (candidate.getAttemptCount() == null ? 0 : candidate.getAttemptCount()) + 1;
                candidate.setStage("CLONING");
                candidate.setProgress(10);
                candidate.setWorkerId(workerId);
                candidate.setFenceToken(newFence);
                candidate.setAttemptCount(newAttempt);
                return ClaimAttempt.claimed(candidate);
            });

            if (attempt == null || attempt.state() == ClaimState.EMPTY) {
                return Optional.empty();
            }
            if (attempt.state() == ClaimState.CLAIMED) {
                return Optional.ofNullable(attempt.payload());
            }
            // DEFERRED：本条冲突任务已延后，继续尝试下一条可执行任务
        }
        return Optional.empty();
    }

    /**
     * 在不持有任何仓库锁的前提下，通过单行 CAS 直接认领指定 ID 的 {@code QUEUED} 索引任务（供 PR 冷启动索引复用，杜绝反向锁死锁）。
     *
     * @param jobIdPk {@code cp_index_job.id} 主键
     * @return CAS 成功返回认领后的任务快照，若已被其他 Worker 抢先认领则返回空
     */
    public Optional<IndexJob> tryClaimQueuedIndexJobById(Long jobIdPk) {
        if (jobIdPk == null) {
            return Optional.empty();
        }
        int leaseSeconds = Math.max(15, properties.getQueue().getLeaseSeconds());
        IndexJob claimed = claimTxTemplate.execute(status -> {
            int updated = indexJobMapper.markClaimed(
                    jobIdPk,
                    workerId,
                    leaseSeconds,
                    "PR 审查冷启动直接认领已有排队索引任务..."
            );
            if (updated <= 0) {
                return null;
            }
            return indexJobMapper.selectById(jobIdPk);
        });
        return Optional.ofNullable(claimed);
    }

    /**
     * 尝试从 {@code cp_pr_review_record} 无锁竞争抢占一条可执行 PR 审查任务。
     *
     * @return 成功抢占并持有最新 {@code fenceToken} 的审查记录，队列空闲返回空
     */
    public Optional<PrReviewRecord> claimNextPrReview() {
        int maxAttempts = Math.max(1, properties.getQueue().getMaxAttempts());
        int leaseSeconds = Math.max(15, properties.getQueue().getLeaseSeconds());

        PrReviewRecord claimed = claimTxTemplate.execute(status -> {
            PrReviewRecord candidate = prReviewRecordMapper.selectNextClaimableForUpdate(maxAttempts);
            if (candidate == null) {
                return null;
            }
            int updated = prReviewRecordMapper.markClaimed(
                    candidate.getId(),
                    workerId,
                    leaseSeconds,
                    "已被 Worker(" + workerId + ") 认领，正在接入远程 PR 智能审查..."
            );
            if (updated <= 0) {
                return null;
            }
            long newFence = (candidate.getFenceToken() == null ? 0L : candidate.getFenceToken()) + 1L;
            int newAttempt = (candidate.getAttemptCount() == null ? 0 : candidate.getAttemptCount()) + 1;
            candidate.setStatus("FETCHING_PR");
            candidate.setWorkerId(workerId);
            candidate.setFenceToken(newFence);
            candidate.setAttemptCount(newAttempt);
            return candidate;
        });
        return Optional.ofNullable(claimed);
    }

    private static String buildWorkerId() {
        String host = "node";
        try {
            String raw = InetAddress.getLocalHost().getHostName();
            if (raw != null && !raw.isBlank()) {
                host = raw.replaceAll("[^A-Za-z0-9_-]", "");
                if (host.length() > 20) {
                    host = host.substring(0, 20);
                }
            }
        } catch (Exception ignored) {
            // 忽略主机名解析失败，使用默认前缀
        }
        String pid = ManagementFactory.getRuntimeMXBean().getName().split("@")[0];
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String id = host + "-" + pid + "-" + suffix;
        return id.length() > 64 ? id.substring(0, 64) : id;
    }

    private static String shortSha(String sha) {
        if (sha == null) {
            return "";
        }
        return sha.length() <= 8 ? sha : sha.substring(0, 8);
    }

    private enum ClaimState {
        EMPTY, DEFERRED, CLAIMED
    }

    private record ClaimAttempt<T>(ClaimState state, T payload) {
        static <T> ClaimAttempt<T> empty() {
            return new ClaimAttempt<>(ClaimState.EMPTY, null);
        }

        static <T> ClaimAttempt<T> deferred() {
            return new ClaimAttempt<>(ClaimState.DEFERRED, null);
        }

        static <T> ClaimAttempt<T> claimed(T payload) {
            return new ClaimAttempt<>(ClaimState.CLAIMED, payload);
        }
    }
}

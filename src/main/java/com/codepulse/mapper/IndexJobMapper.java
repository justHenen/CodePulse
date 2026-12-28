package com.codepulse.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.codepulse.entity.IndexJob;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 仓库异步索引持久化租约任务表数据访问接口（{@code cp_index_job}）。
 * <p>
 * 支撑基于 {@code FOR UPDATE SKIP LOCKED} 的无阻塞多实例抢占、心跳租约续期、Fencing Token CAS 写保护与僵死自动故障转移。
 */
@Mapper
public interface IndexJobMapper extends BaseMapper<IndexJob> {

    /**
     * 无锁竞争抢占最早一条可执行 {@code QUEUED} 索引任务（命中 {@code idx_cp_index_job_claim (stage, queued_at, id)}，无 filesort）。
     *
     * @param maxAttempts 最大允许尝试次数上限
     * @return 待抢占任务（无可用任务返回 {@code null}）
     */
    @Select("""
            SELECT id, job_id, repo_id, target_ref, commit_sha, force_rebuild, activate_version,
                   submitter_user_id, quota_date, stage, progress, message, queued_at, worker_id,
                   fence_token, lease_until, attempt_count, started_at, finished_at, created_at, updated_at
            FROM cp_index_job
            WHERE stage = 'QUEUED'
              AND queued_at <= NOW()
              AND attempt_count < #{maxAttempts}
            ORDER BY queued_at ASC, id ASC
            LIMIT 1
            FOR UPDATE SKIP LOCKED
            """)
    IndexJob selectNextClaimableForUpdate(@Param("maxAttempts") int maxAttempts);

    /**
     * 按业务任务 ID 加行锁读取（用于终态切换短事务内校验 {@code fence_token} 并重读最新 {@code activate_version}）。
     *
     * @param jobId 业务任务 ID
     * @return 任务记录
     */
    @Select("""
            SELECT id, job_id, repo_id, target_ref, commit_sha, force_rebuild, activate_version,
                   submitter_user_id, quota_date, stage, progress, message, queued_at, worker_id,
                   fence_token, lease_until, attempt_count, started_at, finished_at, created_at, updated_at
            FROM cp_index_job
            WHERE job_id = #{jobId}
            FOR UPDATE
            """)
    IndexJob selectByJobIdForUpdate(@Param("jobId") String jobId);

    /**
     * 查询同仓库同 Commit 当前持有未过期租约的运行中索引任务（严格以 MySQL 服务端 {@code NOW()} 判定，防跨节点时钟漂移）。
     */
    @Select("""
            SELECT id, job_id, repo_id, target_ref, commit_sha, force_rebuild, activate_version,
                   submitter_user_id, quota_date, stage, progress, message, queued_at, worker_id,
                   fence_token, lease_until, attempt_count, started_at, finished_at, created_at, updated_at
            FROM cp_index_job
            WHERE repo_id = #{repoId}
              AND commit_sha = #{commitSha}
              AND stage NOT IN ('QUEUED', 'COMPLETED', 'FAILED')
              AND lease_until > NOW()
            ORDER BY id DESC
            LIMIT 1
            """)
    IndexJob selectActiveRunningSameCommit(@Param("repoId") Long repoId,
                                           @Param("commitSha") String commitSha);

    /**
     * 检查指定任务是否仍处于运行中且租约未过期（严格以 MySQL 服务端 {@code NOW()} 判定）。
     */
    @Select("""
            SELECT COUNT(*)
            FROM cp_index_job
            WHERE job_id = #{jobId}
              AND stage NOT IN ('COMPLETED', 'FAILED')
              AND (stage = 'QUEUED' OR lease_until > NOW())
            """)
    long countIfJobStillActive(@Param("jobId") String jobId);

    /**
     * 插入一条已由当前 Worker 预认领的索引任务（所有时间戳均采用 MySQL {@code NOW()}，杜绝 JVM 与数据库时钟漂移）。
     */
    @org.apache.ibatis.annotations.Insert("""
            INSERT INTO cp_index_job (
                job_id, repo_id, target_ref, commit_sha, force_rebuild, activate_version,
                submitter_user_id, quota_date, stage, progress, message,
                queued_at, worker_id, fence_token, lease_until, attempt_count, started_at
            ) VALUES (
                #{job.jobId}, #{job.repoId}, #{job.targetRef}, #{job.commitSha}, #{job.forceRebuild}, #{job.activateVersion},
                #{job.submitterUserId}, #{job.quotaDate}, 'CLONING', 10, #{job.message},
                NOW(), #{job.workerId}, 1, DATE_ADD(NOW(), INTERVAL #{leaseSeconds} SECOND), 1, NOW()
            )
            """)
    @org.apache.ibatis.annotations.Options(useGeneratedKeys = true, keyProperty = "job.id")
    int insertPreClaimed(@Param("job") IndexJob job, @Param("leaseSeconds") int leaseSeconds);

    /**
     * 统计同一仓库、同一 Commit 当前是否已有租约未过期的其他运行中索引任务。
     */
    @Select("""
            SELECT COUNT(*)
            FROM cp_index_job
            WHERE repo_id = #{repoId}
              AND commit_sha = #{commitSha}
              AND id <> #{excludeId}
              AND stage NOT IN ('QUEUED', 'COMPLETED', 'FAILED')
              AND lease_until > NOW()
            """)
    long countActiveRunningSameCommit(@Param("repoId") Long repoId,
                                      @Param("commitSha") String commitSha,
                                      @Param("excludeId") Long excludeId);

    /**
     * 统计同一仓库是否仍有其他 {@code activate_version = 1} 且租约未过期的运行中索引任务。
     */
    @Select("""
            SELECT COUNT(*)
            FROM cp_index_job
            WHERE repo_id = #{repoId}
              AND job_id <> #{excludeJobId}
              AND activate_version = 1
              AND stage NOT IN ('QUEUED', 'COMPLETED', 'FAILED')
              AND lease_until > NOW()
            """)
    long countOtherActiveActivatingJobs(@Param("repoId") Long repoId,
                                        @Param("excludeJobId") String excludeJobId);

    /**
     * 单行 CAS 认领指定 {@code QUEUED} 索引任务（自增 {@code fence_token} 与 {@code attempt_count} 并写入租约）。
     */
    @Update("""
            UPDATE cp_index_job
            SET stage = 'CLONING',
                progress = 10,
                message = #{message},
                worker_id = #{workerId},
                fence_token = fence_token + 1,
                lease_until = DATE_ADD(NOW(), INTERVAL #{leaseSeconds} SECOND),
                attempt_count = attempt_count + 1,
                started_at = COALESCE(started_at, NOW()),
                updated_at = NOW()
            WHERE id = #{id}
              AND stage = 'QUEUED'
            """)
    int markClaimed(@Param("id") Long id,
                    @Param("workerId") String workerId,
                    @Param("leaseSeconds") int leaseSeconds,
                    @Param("message") String message);

    /**
     * 同 Commit 并发冲突时将排队任务退避延后（更新 {@code queued_at}，不消耗 {@code attempt_count}，避免队头活锁）。
     */
    @Update("""
            UPDATE cp_index_job
            SET queued_at = DATE_ADD(NOW(), INTERVAL #{backoffSeconds} SECOND),
                updated_at = NOW()
            WHERE id = #{id}
              AND stage = 'QUEUED'
            """)
    int deferQueuedJob(@Param("id") Long id,
                       @Param("backoffSeconds") int backoffSeconds);

    /**
     * 主动提交复用了进行中的 {@code activate_version = 0} 任务时，原子将其升级为 {@code activate_version = 1}。
     */
    @Update("""
            UPDATE cp_index_job
            SET activate_version = 1,
                updated_at = NOW()
            WHERE id = #{id}
              AND stage NOT IN ('COMPLETED', 'FAILED')
              AND activate_version = 0
            """)
    int upgradeActivateVersion(@Param("id") Long id);

    /**
     * 租约心跳续期（强制校验 {@code worker_id + fence_token} 与非终态）。
     */
    @Update("""
            UPDATE cp_index_job
            SET lease_until = DATE_ADD(NOW(), INTERVAL #{leaseSeconds} SECOND),
                updated_at = NOW()
            WHERE job_id = #{jobId}
              AND worker_id = #{workerId}
              AND fence_token = #{fenceToken}
              AND stage NOT IN ('COMPLETED', 'FAILED')
            """)
    int renewLease(@Param("jobId") String jobId,
                   @Param("workerId") String workerId,
                   @Param("fenceToken") long fenceToken,
                   @Param("leaseSeconds") int leaseSeconds);

    /**
     * 带 Fencing Token CAS 保护的阶段进度推进。
     */
    @Update("""
            UPDATE cp_index_job
            SET stage = #{stage},
                progress = #{progress},
                message = #{message},
                commit_sha = CASE WHEN #{commitSha} IS NOT NULL AND #{commitSha} <> '' THEN #{commitSha} ELSE commit_sha END,
                updated_at = NOW()
            WHERE job_id = #{jobId}
              AND fence_token = #{fenceToken}
              AND stage NOT IN ('COMPLETED', 'FAILED')
            """)
    int updateStageWithFence(@Param("jobId") String jobId,
                             @Param("fenceToken") long fenceToken,
                             @Param("commitSha") String commitSha,
                             @Param("stage") String stage,
                             @Param("progress") int progress,
                             @Param("message") String message);

    /**
     * 带 Fencing Token CAS 保护的成功终态写入。
     */
    @Update("""
            UPDATE cp_index_job
            SET commit_sha = CASE WHEN #{commitSha} IS NOT NULL AND #{commitSha} <> '' THEN #{commitSha} ELSE commit_sha END,
                stage = 'COMPLETED',
                progress = 100,
                message = #{message},
                lease_until = NULL,
                finished_at = NOW(),
                updated_at = NOW()
            WHERE job_id = #{jobId}
              AND fence_token = #{fenceToken}
              AND stage NOT IN ('COMPLETED', 'FAILED')
            """)
    int markCompletedWithFence(@Param("jobId") String jobId,
                               @Param("fenceToken") long fenceToken,
                               @Param("commitSha") String commitSha,
                               @Param("message") String message);

    /**
     * 带 Fencing Token CAS 保护的失败终态写入。
     */
    @Update("""
            UPDATE cp_index_job
            SET stage = 'FAILED',
                message = #{message},
                lease_until = NULL,
                finished_at = NOW(),
                updated_at = NOW()
            WHERE job_id = #{jobId}
              AND fence_token = #{fenceToken}
              AND stage NOT IN ('COMPLETED', 'FAILED')
            """)
    int markFailedWithFence(@Param("jobId") String jobId,
                            @Param("fenceToken") long fenceToken,
                            @Param("message") String message);

    /**
     * 任务超过最大执行时长时确定性 CAS 收口为 {@code FAILED} 并自增 {@code fence_token} 封堵晚归写回。
     */
    @Update("""
            UPDATE cp_index_job
            SET stage = 'FAILED',
                message = #{message},
                lease_until = NULL,
                fence_token = fence_token + 1,
                finished_at = NOW(),
                updated_at = NOW()
            WHERE job_id = #{jobId}
              AND worker_id = #{workerId}
              AND fence_token = #{fenceToken}
              AND stage NOT IN ('COMPLETED', 'FAILED')
            """)
    int markTimedOutWithFence(@Param("jobId") String jobId,
                              @Param("workerId") String workerId,
                              @Param("fenceToken") long fenceToken,
                              @Param("message") String message);

    /**
     * 优雅停机超时未完结时无损放回队列（退回 {@code attempt_count} 且自增 {@code fence_token}）。
     */
    @Update("""
            UPDATE cp_index_job
            SET stage = 'QUEUED',
                progress = 5,
                message = #{message},
                queued_at = NOW(),
                worker_id = '',
                lease_until = NULL,
                attempt_count = GREATEST(0, attempt_count - 1),
                fence_token = fence_token + 1,
                updated_at = NOW()
            WHERE job_id = #{jobId}
              AND worker_id = #{workerId}
              AND fence_token = #{fenceToken}
              AND stage NOT IN ('COMPLETED', 'FAILED')
            """)
    int requeueOnShutdownWithFence(@Param("jobId") String jobId,
                                   @Param("workerId") String workerId,
                                   @Param("fenceToken") long fenceToken,
                                   @Param("message") String message);

    /**
     * 扫描租约已过期（或缺失租约）的执行中索引任务（命中 {@code idx_cp_index_job_lease (stage, lease_until)}）。
     */
    @Select("""
            SELECT id, job_id, repo_id, target_ref, commit_sha, force_rebuild, activate_version,
                   submitter_user_id, quota_date, stage, progress, message, queued_at, worker_id,
                   fence_token, lease_until, attempt_count, started_at, finished_at, created_at, updated_at
            FROM cp_index_job
            WHERE stage NOT IN ('QUEUED', 'COMPLETED', 'FAILED')
              AND (lease_until IS NULL OR lease_until < NOW())
            ORDER BY lease_until ASC, id ASC
            LIMIT #{limit}
            """)
    List<IndexJob> selectExpiredLeaseJobs(@Param("limit") int limit);

    /**
     * 扫描长期滞留未消费的 {@code QUEUED} 索引任务（按 {@code queued_at} 判定，避免重入队后误杀）。
     */
    @Select("""
            SELECT id, job_id, repo_id, target_ref, commit_sha, force_rebuild, activate_version,
                   submitter_user_id, quota_date, stage, progress, message, queued_at, worker_id,
                   fence_token, lease_until, attempt_count, started_at, finished_at, created_at, updated_at
            FROM cp_index_job
            WHERE stage = 'QUEUED'
              AND queued_at < DATE_SUB(NOW(), INTERVAL #{staleMinutes} MINUTE)
            ORDER BY queued_at ASC, id ASC
            LIMIT #{limit}
            """)
    List<IndexJob> selectStaleQueuedJobs(@Param("staleMinutes") int staleMinutes,
                                         @Param("limit") int limit);

    /**
     * 巡检将租约过期且未超重试上限的任务 CAS 放回 {@code QUEUED} 队列（刷新 {@code queued_at} 并递增 {@code fence_token}）。
     */
    @Update("""
            UPDATE cp_index_job
            SET stage = 'QUEUED',
                progress = 5,
                message = #{message},
                queued_at = NOW(),
                worker_id = '',
                lease_until = NULL,
                fence_token = fence_token + 1,
                updated_at = NOW()
            WHERE job_id = #{jobId}
              AND fence_token = #{fenceToken}
              AND stage NOT IN ('QUEUED', 'COMPLETED', 'FAILED')
              AND (lease_until IS NULL OR lease_until < NOW())
            """)
    int requeueExpiredJobWithFence(@Param("jobId") String jobId,
                                   @Param("fenceToken") long fenceToken,
                                   @Param("message") String message);

    /**
     * 巡检将超过重试上限的租约过期任务或长期滞留排队任务 CAS 置为 {@code FAILED}（同时递增 {@code fence_token}）。
     */
    @Update("""
            UPDATE cp_index_job
            SET stage = 'FAILED',
                message = #{message},
                worker_id = '',
                lease_until = NULL,
                fence_token = fence_token + 1,
                finished_at = NOW(),
                updated_at = NOW()
            WHERE job_id = #{jobId}
              AND fence_token = #{fenceToken}
              AND stage NOT IN ('COMPLETED', 'FAILED')
            """)
    int failExpiredOrStaleJobWithFence(@Param("jobId") String jobId,
                                       @Param("fenceToken") long fenceToken,
                                       @Param("message") String message);
}

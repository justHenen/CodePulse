package com.codepulse.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.codepulse.entity.PrReviewRecord;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * GitHub PR 智能 Code Review 持久化租约任务表数据访问接口（{@code cp_pr_review_record}）。
 */
@Mapper
public interface PrReviewRecordMapper extends BaseMapper<PrReviewRecord> {

    /**
     * 无锁竞争抢占最早一条可执行 {@code QUEUED} PR 审查任务（命中 {@code idx_cp_pr_review_claim (status, queued_at, id)}，无 filesort）。
     *
     * @param maxAttempts 最大允许尝试次数上限
     * @return 待抢占审查记录（无可用任务返回 {@code null}）
     */
    @Select("""
            SELECT id, review_id, repo_id, repo_key, pr_number, pr_url, pr_title, pr_author,
                   base_branch, head_branch, base_commit_sha, head_commit_sha, indexed_commit_sha,
                   force_review, submitter_user_id, quota_date, context_mode, cache_hit, reused_from_review_id,
                   risk_level, changed_file_count, added_lines, deleted_lines, context_item_count,
                   p0_count, p1_count, p2_count, status, queued_at, worker_id, fence_token, lease_until,
                   attempt_count, summary, findings_json, contexts_json, report_object, report_markdown,
                   review_cost_ms, created_at, updated_at
            FROM cp_pr_review_record
            WHERE status = 'QUEUED'
              AND queued_at <= NOW()
              AND attempt_count < #{maxAttempts}
            ORDER BY queued_at ASC, id ASC
            LIMIT 1
            FOR UPDATE SKIP LOCKED
            """)
    PrReviewRecord selectNextClaimableForUpdate(@Param("maxAttempts") int maxAttempts);

    /**
     * 单行 CAS 认领指定 {@code QUEUED} PR 审查任务（自增 {@code fence_token} 与 {@code attempt_count} 并写入租约）。
     */
    @Update("""
            UPDATE cp_pr_review_record
            SET status = 'FETCHING_PR',
                summary = #{summary},
                worker_id = #{workerId},
                fence_token = fence_token + 1,
                lease_until = DATE_ADD(NOW(), INTERVAL #{leaseSeconds} SECOND),
                attempt_count = attempt_count + 1,
                updated_at = NOW()
            WHERE id = #{id}
              AND status = 'QUEUED'
            """)
    int markClaimed(@Param("id") Long id,
                    @Param("workerId") String workerId,
                    @Param("leaseSeconds") int leaseSeconds,
                    @Param("summary") String summary);

    /**
     * 租约心跳续期（强制校验 {@code worker_id + fence_token} 与非终态）。
     */
    @Update("""
            UPDATE cp_pr_review_record
            SET lease_until = DATE_ADD(NOW(), INTERVAL #{leaseSeconds} SECOND),
                updated_at = NOW()
            WHERE review_id = #{reviewId}
              AND worker_id = #{workerId}
              AND fence_token = #{fenceToken}
              AND status NOT IN ('COMPLETED', 'FAILED')
            """)
    int renewLease(@Param("reviewId") String reviewId,
                   @Param("workerId") String workerId,
                   @Param("fenceToken") long fenceToken,
                   @Param("leaseSeconds") int leaseSeconds);

    /**
     * 带 Fencing Token CAS 保护的中间阶段状态推进。
     */
    @Update("""
            UPDATE cp_pr_review_record
            SET status = #{status},
                summary = #{summary},
                updated_at = NOW()
            WHERE review_id = #{reviewId}
              AND fence_token = #{fenceToken}
              AND status NOT IN ('COMPLETED', 'FAILED')
            """)
    int updateStatusWithFence(@Param("reviewId") String reviewId,
                              @Param("fenceToken") long fenceToken,
                              @Param("status") String status,
                              @Param("summary") String summary);

    /**
     * 带 Fencing Token CAS 保护的失败终态写入。
     */
    @Update("""
            UPDATE cp_pr_review_record
            SET status = 'FAILED',
                summary = #{summary},
                lease_until = NULL,
                updated_at = NOW()
            WHERE review_id = #{reviewId}
              AND fence_token = #{fenceToken}
              AND status NOT IN ('COMPLETED', 'FAILED')
            """)
    int markFailedWithFence(@Param("reviewId") String reviewId,
                            @Param("fenceToken") long fenceToken,
                            @Param("summary") String summary);

    /**
     * 审查任务超过最大允许执行时长时确定性 CAS 收口为 {@code FAILED} 并自增 {@code fence_token}。
     */
    @Update("""
            UPDATE cp_pr_review_record
            SET status = 'FAILED',
                summary = #{summary},
                lease_until = NULL,
                fence_token = fence_token + 1,
                updated_at = NOW()
            WHERE review_id = #{reviewId}
              AND worker_id = #{workerId}
              AND fence_token = #{fenceToken}
              AND status NOT IN ('COMPLETED', 'FAILED')
            """)
    int markTimedOutWithFence(@Param("reviewId") String reviewId,
                              @Param("workerId") String workerId,
                              @Param("fenceToken") long fenceToken,
                              @Param("summary") String summary);

    /**
     * 优雅停机超时未完结时无损放回队列（退回 {@code attempt_count} 且自增 {@code fence_token}）。
     */
    @Update("""
            UPDATE cp_pr_review_record
            SET status = 'QUEUED',
                summary = #{summary},
                queued_at = NOW(),
                worker_id = '',
                lease_until = NULL,
                attempt_count = GREATEST(0, attempt_count - 1),
                fence_token = fence_token + 1,
                updated_at = NOW()
            WHERE review_id = #{reviewId}
              AND worker_id = #{workerId}
              AND fence_token = #{fenceToken}
              AND status NOT IN ('COMPLETED', 'FAILED')
            """)
    int requeueOnShutdownWithFence(@Param("reviewId") String reviewId,
                                   @Param("workerId") String workerId,
                                   @Param("fenceToken") long fenceToken,
                                   @Param("summary") String summary);

    /**
     * 扫描租约已过期（或缺失租约）的执行中 PR 审查任务（命中 {@code idx_cp_pr_review_lease (status, lease_until)}）。
     */
    @Select("""
            SELECT id, review_id, repo_id, repo_key, pr_number, pr_url, pr_title, pr_author,
                   base_branch, head_branch, base_commit_sha, head_commit_sha, indexed_commit_sha,
                   force_review, submitter_user_id, quota_date, context_mode, cache_hit, reused_from_review_id,
                   risk_level, changed_file_count, added_lines, deleted_lines, context_item_count,
                   p0_count, p1_count, p2_count, status, queued_at, worker_id, fence_token, lease_until,
                   attempt_count, summary, findings_json, contexts_json, report_object, report_markdown,
                   review_cost_ms, created_at, updated_at
            FROM cp_pr_review_record
            WHERE status NOT IN ('QUEUED', 'COMPLETED', 'FAILED')
              AND (lease_until IS NULL OR lease_until < NOW())
            ORDER BY lease_until ASC, id ASC
            LIMIT #{limit}
            """)
    List<PrReviewRecord> selectExpiredLeaseReviews(@Param("limit") int limit);

    /**
     * 扫描长期滞留未消费的 {@code QUEUED} PR 审查任务（按 {@code queued_at} 判定）。
     */
    @Select("""
            SELECT id, review_id, repo_id, repo_key, pr_number, pr_url, pr_title, pr_author,
                   base_branch, head_branch, base_commit_sha, head_commit_sha, indexed_commit_sha,
                   force_review, submitter_user_id, quota_date, context_mode, cache_hit, reused_from_review_id,
                   risk_level, changed_file_count, added_lines, deleted_lines, context_item_count,
                   p0_count, p1_count, p2_count, status, queued_at, worker_id, fence_token, lease_until,
                   attempt_count, summary, findings_json, contexts_json, report_object, report_markdown,
                   review_cost_ms, created_at, updated_at
            FROM cp_pr_review_record
            WHERE status = 'QUEUED'
              AND queued_at < DATE_SUB(NOW(), INTERVAL #{staleMinutes} MINUTE)
            ORDER BY queued_at ASC, id ASC
            LIMIT #{limit}
            """)
    List<PrReviewRecord> selectStaleQueuedReviews(@Param("staleMinutes") int staleMinutes,
                                                  @Param("limit") int limit);

    /**
     * 巡检将租约过期且未超重试上限的 PR 审查任务 CAS 放回 {@code QUEUED} 队列。
     */
    @Update("""
            UPDATE cp_pr_review_record
            SET status = 'QUEUED',
                summary = #{summary},
                queued_at = NOW(),
                worker_id = '',
                lease_until = NULL,
                fence_token = fence_token + 1,
                updated_at = NOW()
            WHERE review_id = #{reviewId}
              AND fence_token = #{fenceToken}
              AND status NOT IN ('QUEUED', 'COMPLETED', 'FAILED')
              AND (lease_until IS NULL OR lease_until < NOW())
            """)
    int requeueExpiredReviewWithFence(@Param("reviewId") String reviewId,
                                      @Param("fenceToken") long fenceToken,
                                      @Param("summary") String summary);

    /**
     * 巡检将超过重试上限或长期滞留排队的 PR 审查任务 CAS 置为 {@code FAILED}。
     */
    @Update("""
            UPDATE cp_pr_review_record
            SET status = 'FAILED',
                summary = #{summary},
                worker_id = '',
                lease_until = NULL,
                fence_token = fence_token + 1,
                updated_at = NOW()
            WHERE review_id = #{reviewId}
              AND fence_token = #{fenceToken}
              AND status NOT IN ('COMPLETED', 'FAILED')
            """)
    int failExpiredOrStaleReviewWithFence(@Param("reviewId") String reviewId,
                                          @Param("fenceToken") long fenceToken,
                                          @Param("summary") String summary);
}

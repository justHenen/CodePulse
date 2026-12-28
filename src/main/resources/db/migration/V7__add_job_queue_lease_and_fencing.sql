-- Flyway V7：将 cp_index_job 与 cp_pr_review_record 升级为支持 SKIP LOCKED 抢占、租约心跳与 Fencing Token CAS 的持久化异步任务队列

-- 1. 仓库主表新增生效任务单调序号，防止并发或重试的旧 Commit 索引任务覆盖更新的生效版本
ALTER TABLE cp_repo_project
    ADD COLUMN active_index_job_id BIGINT NOT NULL DEFAULT 0 COMMENT '当前生效版本对应的索引任务主键 ID（单调防旧覆盖新）' AFTER active_commit_sha;

-- 2. 仓库异步索引任务表升级为持久化租约队列（抢占索引与租约回收索引分离，避免 filesort 锁整批任务）
ALTER TABLE cp_index_job
    ADD COLUMN force_rebuild     TINYINT(1)  NOT NULL DEFAULT 0                 COMMENT '是否强制重建同一 Commit 索引（1=强制，0=幂等复用）' AFTER commit_sha,
    ADD COLUMN activate_version  TINYINT(1)  NOT NULL DEFAULT 1                 COMMENT '完成后是否切换仓库生效版本（1=切换，0=仅建指定 Commit 索引供 PR 检索）' AFTER force_rebuild,
    ADD COLUMN submitter_user_id BIGINT      NULL                               COMMENT '提交任务的用户 ID（用于零消耗复用场景精确退还每日 AI 额度）' AFTER activate_version,
    ADD COLUMN quota_date        CHAR(8)     NOT NULL DEFAULT ''                COMMENT '扣减每日 AI 额度对应的自然日（yyyyMMdd，防跨零点退错天）' AFTER submitter_user_id,
    ADD COLUMN queued_at         DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '入队或重入队可执行时间（兼作同 Commit 冲突退避时间戳）' AFTER message,
    ADD COLUMN worker_id         VARCHAR(64) NOT NULL DEFAULT ''                COMMENT '当前持有执行租约的 Worker 实例标识' AFTER queued_at,
    ADD COLUMN fence_token       BIGINT      NOT NULL DEFAULT 0                 COMMENT '单调递增围栏令牌（抢占与回收时自增，所有状态写入强制 CAS 校验）' AFTER worker_id,
    ADD COLUMN lease_until       DATETIME    NULL                               COMMENT '当前执行租约过期时间（心跳定时续期）' AFTER fence_token,
    ADD COLUMN attempt_count     INT         NOT NULL DEFAULT 0                 COMMENT '已抢占执行次数（防毒丸任务无限重入）' AFTER lease_until,
    ADD KEY idx_cp_index_job_claim (stage, queued_at, id),
    ADD KEY idx_cp_index_job_lease (stage, lease_until),
    ADD KEY idx_cp_index_job_repo_commit_stage (repo_id, commit_sha, stage, lease_until);

-- 3. PR 智能审查记录表升级为持久化租约队列
ALTER TABLE cp_pr_review_record
    ADD COLUMN force_review      TINYINT(1)  NOT NULL DEFAULT 0                 COMMENT '是否忽略同 Head Commit 历史报告强制重审（1=强制，0=允许复用）' AFTER indexed_commit_sha,
    ADD COLUMN submitter_user_id BIGINT      NULL                               COMMENT '提交审查的用户 ID（用于命中历史报告零消耗复用时退还每日 AI 额度）' AFTER force_review,
    ADD COLUMN quota_date        CHAR(8)     NOT NULL DEFAULT ''                COMMENT '扣减每日 AI 额度对应的自然日（yyyyMMdd，防跨零点退错天）' AFTER submitter_user_id,
    ADD COLUMN queued_at         DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '入队或重入队可执行时间' AFTER status,
    ADD COLUMN worker_id         VARCHAR(64) NOT NULL DEFAULT ''                COMMENT '当前持有执行租约的 Worker 实例标识' AFTER queued_at,
    ADD COLUMN fence_token       BIGINT      NOT NULL DEFAULT 0                 COMMENT '单调递增围栏令牌（抢占与回收时自增，所有状态写入强制 CAS 校验）' AFTER worker_id,
    ADD COLUMN lease_until       DATETIME    NULL                               COMMENT '当前执行租约过期时间（心跳定时续期）' AFTER fence_token,
    ADD COLUMN attempt_count     INT         NOT NULL DEFAULT 0                 COMMENT '已抢占执行次数（防毒丸任务无限重入）' AFTER lease_until,
    ADD KEY idx_cp_pr_review_claim (status, queued_at, id),
    ADD KEY idx_cp_pr_review_lease (status, lease_until);

-- 4. 历史数据回填与升级前遗留中间态收敛（防止升级后旧任务因 lease_until IS NULL 永久卡死且阻断后续查重）
UPDATE cp_index_job SET queued_at = created_at;
UPDATE cp_pr_review_record SET queued_at = created_at;

UPDATE cp_index_job
SET stage = 'FAILED',
    message = '系统升级至租约任务队列架构，历史中断任务已自动收敛，请重新提交',
    finished_at = NOW(),
    lease_until = NULL
WHERE stage NOT IN ('QUEUED', 'COMPLETED', 'FAILED');

UPDATE cp_repo_project
SET status = CASE WHEN active_commit_sha <> '' THEN 'READY' ELSE 'FAILED' END,
    last_error = CASE WHEN active_commit_sha <> '' THEN '' ELSE '系统升级时历史索引任务已中断，请重新提交' END
WHERE status = 'INDEXING';

UPDATE cp_pr_review_record
SET status = 'FAILED',
    summary = '系统升级至租约任务队列架构，历史中断审查任务已自动收敛，请重新提交',
    lease_until = NULL
WHERE status NOT IN ('QUEUED', 'COMPLETED', 'FAILED');

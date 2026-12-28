-- Flyway V6：为 PR 审查记录表补充缓存复用标识与来源任务追踪字段

ALTER TABLE cp_pr_review_record
    ADD COLUMN cache_hit TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否命中同提交历史报告零消耗复用（1=复用，0=新执行）' AFTER context_mode,
    ADD COLUMN reused_from_review_id VARCHAR(64) NOT NULL DEFAULT '' COMMENT '命中复用时的原始审查任务 ID' AFTER cache_hit;

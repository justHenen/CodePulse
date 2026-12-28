-- Flyway V3：上下文增强型 GitHub PR 智能 Code Review 记录表

CREATE TABLE IF NOT EXISTS cp_pr_review_record (
    id                 BIGINT        NOT NULL AUTO_INCREMENT COMMENT '审查记录自增主键 ID',
    review_id          VARCHAR(64)   NOT NULL COMMENT '全局唯一审查任务 ID（如 prrev-xxxx）',
    repo_id            BIGINT        NULL COMMENT '关联已索引仓库主键 ID（未索引库纯 Diff 审查时为 NULL）',
    repo_key           VARCHAR(128)  NOT NULL COMMENT '规范化仓库标识（owner/repo）',
    pr_number          INT           NOT NULL COMMENT 'GitHub Pull Request 编号',
    pr_url             VARCHAR(512)  NOT NULL COMMENT '标准 GitHub PR HTTPS 地址',
    pr_title           VARCHAR(512)  NOT NULL DEFAULT '' COMMENT 'PR 标题',
    pr_author          VARCHAR(128)  NOT NULL DEFAULT '' COMMENT 'PR 提交作者',
    base_branch        VARCHAR(128)  NOT NULL DEFAULT '' COMMENT '目标合入分支名',
    head_branch        VARCHAR(128)  NOT NULL DEFAULT '' COMMENT '源开发分支名',
    base_commit_sha    VARCHAR(64)   NOT NULL DEFAULT '' COMMENT 'Base Commit SHA',
    head_commit_sha    VARCHAR(64)   NOT NULL DEFAULT '' COMMENT 'Head Commit SHA',
    indexed_commit_sha VARCHAR(64)   NOT NULL DEFAULT '' COMMENT '用于上下文增强召回的已索引 Commit SHA',
    context_mode       VARCHAR(32)   NOT NULL DEFAULT 'DIFF_ONLY' COMMENT '上下文模式：CONTEXT_ENHANCED / DIFF_ONLY',
    risk_level         VARCHAR(16)   NOT NULL DEFAULT 'LOW' COMMENT '总体风险等级：HIGH / MEDIUM / LOW / CLEAN',
    changed_file_count INT           NOT NULL DEFAULT 0 COMMENT 'PR 变更文件总数',
    added_lines        INT           NOT NULL DEFAULT 0 COMMENT '新增代码行数',
    deleted_lines      INT           NOT NULL DEFAULT 0 COMMENT '删除代码行数',
    context_item_count INT           NOT NULL DEFAULT 0 COMMENT '自动召回的调用方/被调用方/关联配置上下文条数',
    p0_count           INT           NOT NULL DEFAULT 0 COMMENT 'P0 阻断级缺陷数',
    p1_count           INT           NOT NULL DEFAULT 0 COMMENT 'P1 严重级缺陷数',
    p2_count           INT           NOT NULL DEFAULT 0 COMMENT 'P2 建议优化级缺陷数',
    status             VARCHAR(16)   NOT NULL DEFAULT 'COMPLETED' COMMENT '审查状态：COMPLETED / FAILED',
    summary            VARCHAR(2000) NOT NULL DEFAULT '' COMMENT 'AI 总体审查结论摘要',
    findings_json      MEDIUMTEXT    NOT NULL COMMENT '结构化缺陷清单 JSON 数组',
    contexts_json      MEDIUMTEXT    NULL COMMENT '召回的调用链与关联配置上下文摘要 JSON 数组',
    report_object      VARCHAR(256)  NOT NULL DEFAULT '' COMMENT 'MinIO Markdown 审查报告对象路径',
    report_markdown    MEDIUMTEXT    NOT NULL COMMENT '完整 Markdown 审查报告正文（兼作 MinIO 降级下载兜底）',
    review_cost_ms     BIGINT        NOT NULL DEFAULT 0 COMMENT '本次 PR 审查总耗时（毫秒）',
    created_at         DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at         DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_cp_pr_review_id (review_id),
    KEY idx_cp_pr_review_repo_pr (repo_key, pr_number, created_at),
    KEY idx_cp_pr_review_repo_id (repo_id, created_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
  COMMENT = 'GitHub PR 上下文增强型智能 Code Review 审查记录表';

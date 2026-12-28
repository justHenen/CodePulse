-- Flyway V1：CodePulse 核心基础表（仓库主表与异步索引任务表）

CREATE TABLE IF NOT EXISTS cp_repo_project (
    id                 BIGINT       NOT NULL AUTO_INCREMENT COMMENT '仓库主键 ID',
    repo_key           VARCHAR(128) NOT NULL COMMENT '规范化仓库标识（owner/repo，全局唯一）',
    repo_url           VARCHAR(512) NOT NULL COMMENT '标准 GitHub HTTPS 仓库地址',
    default_branch     VARCHAR(64)  NOT NULL DEFAULT 'main' COMMENT '目标分支名',
    active_commit_sha  VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '当前已就绪生效的 Commit SHA',
    snapshot_object    VARCHAR(256) NOT NULL DEFAULT '' COMMENT 'MinIO 源码快照归档对象路径',
    indexed_file_count INT          NOT NULL DEFAULT 0 COMMENT '已索引源码文件数',
    indexed_chunk_count INT         NOT NULL DEFAULT 0 COMMENT '已入库 AST 切片与符号数',
    status             VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT '仓库状态：PENDING / INDEXING / READY / FAILED',
    last_error         VARCHAR(512) NOT NULL DEFAULT '' COMMENT '最近一次失败原因摘要',
    created_at         DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at         DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_cp_repo_key (repo_key),
    KEY idx_cp_repo_status (status)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
  COMMENT = 'GitHub 仓库元数据与生效版本表';

CREATE TABLE IF NOT EXISTS cp_index_job (
    id           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '任务自增主键 ID',
    job_id       VARCHAR(64)  NOT NULL COMMENT '全局唯一业务任务 ID（如 job-xxxx）',
    repo_id      BIGINT       NOT NULL COMMENT '关联仓库主键 ID（cp_repo_project.id）',
    target_ref   VARCHAR(64)  NOT NULL DEFAULT 'main' COMMENT '目标分支或提交引用',
    commit_sha   VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '本次实际拉取解析的 Commit SHA',
    stage        VARCHAR(32)  NOT NULL DEFAULT 'QUEUED' COMMENT '阶段：QUEUED / CLONING / PARSING_AST / EMBEDDING / SWITCHING / COMPLETED / FAILED',
    progress     INT          NOT NULL DEFAULT 0 COMMENT '进度百分比（0 ~ 100）',
    message      VARCHAR(512) NOT NULL DEFAULT '' COMMENT '当前阶段中文说明或错误摘要',
    started_at   DATETIME     NULL COMMENT '开始执行时间',
    finished_at  DATETIME     NULL COMMENT '结束时间',
    created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    updated_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_cp_index_job_id (job_id),
    KEY idx_cp_index_job_repo (repo_id, created_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
  COMMENT = '仓库异步解析与向量索引任务表';

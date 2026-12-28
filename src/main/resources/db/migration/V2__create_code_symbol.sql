-- Flyway V2：代码 AST 符号与结构化切片表（支持多仓库/多 Commit 隔离、精确行号溯源与后续 BM25/调用图检索）

CREATE TABLE IF NOT EXISTS cp_code_symbol (
    id             BIGINT        NOT NULL AUTO_INCREMENT COMMENT '符号切片主键 ID',
    point_id       VARCHAR(64)   NOT NULL COMMENT '对应 Qdrant 向量 Point UUID（按版本与位置稳定幂等生成）',
    repo_id        BIGINT        NOT NULL COMMENT '所属仓库主键 ID（cp_repo_project.id）',
    commit_sha     VARCHAR(64)   NOT NULL COMMENT '所属 Commit SHA（多版本物理隔离键）',
    file_path      VARCHAR(512)  NOT NULL COMMENT '仓库内 POSIX 相对文件路径',
    language       VARCHAR(32)   NOT NULL COMMENT '源码语言（java/python/go/typescript/javascript/yaml/markdown/sql/xml/other）',
    symbol_type    VARCHAR(32)   NOT NULL COMMENT '符号类型（CLASS/INTERFACE/ENUM/RECORD/METHOD/CONSTRUCTOR/SECTION/CHUNK）',
    symbol_name    VARCHAR(256)  NOT NULL DEFAULT '' COMMENT '短符号名称（类名、方法名或文档章节标题）',
    qualified_name VARCHAR(512)  NOT NULL DEFAULT '' COMMENT '全限定符号名（如 com.codepulse.service.Foo#bar）',
    signature      VARCHAR(1024) NOT NULL DEFAULT '' COMMENT '完整类声明或方法签名',
    annotations    VARCHAR(1024) NOT NULL DEFAULT '' COMMENT '注解清单（JSON 数组字符串）',
    called_symbols TEXT          NULL COMMENT '方法体内调用的符号清单（JSON 数组字符串）',
    start_line     INT           NOT NULL COMMENT '起始行号（1-based，含）',
    end_line       INT           NOT NULL COMMENT '结束行号（1-based，含）',
    content        MEDIUMTEXT    NOT NULL COMMENT '对应精确行号范围的源码原文',
    content_hash   VARCHAR(64)   NOT NULL DEFAULT '' COMMENT '切片正文 SHA-256 摘要',
    created_at     DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '入库时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_cp_symbol_point (point_id),
    KEY idx_cp_symbol_repo_commit_file (repo_id, commit_sha, file_path(191)),
    KEY idx_cp_symbol_repo_commit_name (repo_id, commit_sha, symbol_name(128)),
    KEY idx_cp_symbol_repo_commit_type (repo_id, commit_sha, symbol_type),
    FULLTEXT KEY ft_cp_symbol_search (symbol_name, qualified_name, signature, content) WITH PARSER ngram
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
  COMMENT = 'AST 解析代码符号与结构化切片表';

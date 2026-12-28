-- Flyway V5：用户账号表（支持标准注册登录、Redis Session + HttpOnly Cookie 鉴权与用户级限流配额）

CREATE TABLE IF NOT EXISTS cp_user_account (
    id            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '用户主键 ID',
    username      VARCHAR(64)  NOT NULL COMMENT '登录用户名（全局唯一，小写规范化存储）',
    display_name  VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '展示昵称',
    password_hash VARCHAR(256) NOT NULL COMMENT 'PBKDF2WithHmacSHA256 加盐密码哈希',
    role          VARCHAR(16)  NOT NULL DEFAULT 'USER' COMMENT '角色：USER / ADMIN',
    status        VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE' COMMENT '状态：ACTIVE / DISABLED',
    created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '注册时间',
    updated_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_cp_user_username (username),
    KEY idx_cp_user_status (status)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_unicode_ci
  COMMENT = 'CodePulse 平台用户账号表';

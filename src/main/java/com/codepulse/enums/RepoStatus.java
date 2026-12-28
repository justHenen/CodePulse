package com.codepulse.enums;

/**
 * 仓库索引就绪状态枚举（对应 {@code cp_repo_project.status} 字段）。
 */
public enum RepoStatus {

    /**
     * 待索引（仓库刚创建尚未开始首次索引）。
     */
    PENDING,

    /**
     * 异步索引执行中。
     */
    INDEXING,

    /**
     * 已就绪（存在有效 {@code activeCommitSha} 可供检索与审查）。
     */
    READY,

    /**
     * 索引失败且当前无可用生效版本。
     */
    FAILED
}

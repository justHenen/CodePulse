package com.codepulse.enums;

/**
 * 仓库异步索引任务阶段枚举（对应 {@code cp_index_job.stage} 字段）。
 */
public enum IndexJobStage {

    /**
     * 已落库持久化至任务队列，等待 Worker 抢占执行。
     */
    QUEUED,

    /**
     * 正在通过 JGit 执行浅克隆。
     */
    CLONING,

    /**
     * 正在执行 JavaParser AST 解析、多语言切片与 MinIO 快照归档。
     */
    PARSING_AST,

    /**
     * 正在批量向量化并写入 Qdrant 向量集合。
     */
    EMBEDDING,

    /**
     * 正在短事务落库符号表并切换生效 Commit 版本、清理旧版本向量。
     */
    SWITCHING,

    /**
     * 任务已全部完成。
     */
    COMPLETED,

    /**
     * 任务执行失败。
     */
    FAILED;

    /**
     * 判断当前阶段是否已进入终态（不再产生后续进度事件）。
     *
     * @return {@code true} 表示终态（COMPLETED 或 FAILED）
     */
    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED;
    }
}

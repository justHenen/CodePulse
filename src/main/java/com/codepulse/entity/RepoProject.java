package com.codepulse.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * GitHub 仓库元数据与当前生效版本实体（映射 {@code cp_repo_project} 表）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("cp_repo_project")
public class RepoProject {

    /**
     * 仓库主键 ID。
     */
    @TableId(type = IdType.AUTO)
    private Long id;

    /**
     * 规范化仓库标识（小写 {@code owner/repo}，全局唯一）。
     */
    private String repoKey;

    /**
     * 规范化 GitHub HTTPS 仓库地址（{@code https://github.com/owner/repo}）。
     */
    private String repoUrl;

    /**
     * 目标默认分支名。
     */
    private String defaultBranch;

    /**
     * 当前已就绪生效的 Commit SHA（检索与符号查询强制按此版本隔离）。
     */
    private String activeCommitSha;

    /**
     * 当前生效版本对应的索引任务主键 ID（单调递增，防止并发或重试的旧 Commit 反向覆盖新版本）。
     */
    private Long activeIndexJobId;

    /**
     * MinIO 源码快照归档对象路径。
     */
    private String snapshotObject;

    /**
     * 当前生效版本已索引源码文件数。
     */
    private Integer indexedFileCount;

    /**
     * 当前生效版本已入库 AST 切片与符号数。
     */
    private Integer indexedChunkCount;

    /**
     * 仓库状态（{@code PENDING / INDEXING / READY / FAILED}）。
     */
    private String status;

    /**
     * 最近一次索引失败原因摘要。
     */
    private String lastError;

    /**
     * 创建时间。
     */
    private LocalDateTime createdAt;

    /**
     * 最后更新时间。
     */
    private LocalDateTime updatedAt;
}

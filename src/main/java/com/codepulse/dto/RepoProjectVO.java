package com.codepulse.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 仓库元信息与当前生效索引版本视图对象。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RepoProjectVO {

    private Long id;
    private String repoKey;
    private String repoUrl;
    private String defaultBranch;
    private String activeCommitSha;
    private String snapshotObject;
    private Integer indexedFileCount;
    private Integer indexedChunkCount;
    private String status;
    private String lastError;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}

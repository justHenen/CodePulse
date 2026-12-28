package com.codepulse.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 仓库异步索引任务状态视图对象。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class IndexJobVO {

    private String jobId;
    private Long repoId;
    private String repoKey;
    private String targetRef;
    private String commitSha;
    private String stage;
    private Integer progress;
    private String message;
    private LocalDateTime startedAt;
    private LocalDateTime finishedAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}

package com.codepulse.dto;

import com.codepulse.enums.IndexJobStage;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 仓库异步索引任务实时进度事件（通过 Redis Pub/Sub 跨实例广播并推送至前端 SSE）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class IndexJobEvent {

    /**
     * 业务任务 ID。
     */
    private String jobId;

    /**
     * 仓库主键 ID。
     */
    private Long repoId;

    /**
     * 规范仓库名（{@code owner/repo}）。
     */
    private String repoKey;

    /**
     * 本次任务对应的 Commit SHA。
     */
    private String commitSha;

    /**
     * 当前任务阶段（{@link IndexJobStage} 名称）。
     */
    private String stage;

    /**
     * 进度百分比（0 ~ 100）。
     */
    private int progress;

    /**
     * 当前阶段中文说明或失败原因摘要。
     */
    private String message;

    /**
     * 已解析源码文件数（尚未知时为 {@code null}）。
     */
    private Integer indexedFileCount;

    /**
     * 已解析 AST 符号切片数（尚未知时为 {@code null}）。
     */
    private Integer indexedChunkCount;

    /**
     * 事件生成时间（ISO-8601 字符串）。
     */
    private String timestamp;

    /**
     * 判断当前事件是否代表任务已进入终态。
     *
     * @return {@code true} 表示 COMPLETED 或 FAILED
     */
    @JsonIgnore
    public boolean isTerminal() {
        return IndexJobStage.COMPLETED.name().equals(stage)
                || IndexJobStage.FAILED.name().equals(stage);
    }
}

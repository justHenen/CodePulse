package com.codepulse.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 受控源码片段与行号高亮查看响应视图。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SourceSnippetVO {

    private Long repoId;
    private String repoKey;
    private String commitSha;
    private String filePath;
    private String language;
    private int totalLines;
    private int windowStartLine;
    private int windowEndLine;
    private int highlightStartLine;
    private int highlightEndLine;

    /**
     * 源码读取来源：{@code MINIO_SNAPSHOT}（完整快照上下文）或 {@code SYMBOL_TABLE}（符号表切片降级重建）。
     */
    private String sourceOrigin;

    /**
     * 窗口内的带行号与高亮标记源码行列表。
     */
    private List<SourceLineVO> lines;
}

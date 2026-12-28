package com.codepulse.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 受控源码查看器的单行代码与高亮状态视图。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SourceLineVO {

    /**
     * 1-based 源码行号。
     */
    private int lineNumber;

    /**
     * 该行原始代码文本。
     */
    private String content;

    /**
     * 是否位于调用方请求高亮的 {@code [highlightStartLine, highlightEndLine]} 区间内。
     */
    private boolean highlighted;
}

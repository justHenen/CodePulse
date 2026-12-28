package com.codepulse.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * PR 智能 Code Review 单条结构化缺陷视图。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PrReviewFindingVO {

    /**
     * 严重级别：{@code P0} / {@code P1} / {@code P2}。
     */
    private String severity;

    /**
     * 严重级别中文标签（阻断合入 / 严重缺陷 / 规范建议）。
     */
    private String severityLabel;

    /**
     * 审查维度：{@code SECURITY} / {@code CONCURRENCY_TRANSACTION} / {@code PERFORMANCE} / {@code CODE_QUALITY}。
     */
    private String dimension;

    /**
     * 审查维度中文名称（安全 / 并发与事务 / 性能 / 规范）。
     */
    private String dimensionLabel;

    /**
     * 简明缺陷标题。
     */
    private String title;

    /**
     * 仓库内规范相对文件路径。
     */
    private String filePath;

    /**
     * 问题起始行号（1-based）。
     */
    private int startLine;

    /**
     * 问题结束行号（1-based）。
     */
    private int endLine;

    /**
     * 标准代码行号定位标记（如 {@code [src/main/java/OrderService.java:L45-L62]}）。
     */
    private String citationTag;

    /**
     * 问题根因与调用链/上下文影响分析。
     */
    private String evidence;

    /**
     * 可执行修复建议或参考改动。
     */
    private String suggestion;
}

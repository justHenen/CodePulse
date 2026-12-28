package com.codepulse.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * PR 审查自动召回的增强上下文条目视图（变更符号 / 调用方 / 被调用方 / 关联配置 / 语义相关）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PrReviewContextVO {

    private String relationType;
    private String reason;
    private String filePath;
    private String language;
    private String symbolType;
    private String symbolName;
    private String qualifiedName;
    private int startLine;
    private int endLine;
    private String citationTag;
}

package com.codepulse.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 已通过白名单校验的精确行号代码引用视图。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CitationVO {

    /**
     * 标准引用标签（如 {@code [src/main/java/com/codepulse/interceptor/ApiTokenInterceptor.java:L45-L68]}）。
     */
    private String tag;

    /**
     * 仓库内规范 POSIX 相对路径。
     */
    private String filePath;

    /**
     * 短文件名。
     */
    private String fileName;

    /**
     * 起始行号（1-based，含）。
     */
    private int startLine;

    /**
     * 结束行号（1-based，含）。
     */
    private int endLine;

    /**
     * 关联 AST 符号名称。
     */
    private String symbolName;

    /**
     * 关联 AST 符号类型。
     */
    private String symbolType;

    /**
     * 关联向量与符号点位 ID。
     */
    private String pointId;

    /**
     * 对应证据的 Rerank 精排相关度得分。
     */
    private Double rerankScore;
}

package com.codepulse.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 单个 AST 代码符号或结构化切片展示视图对象。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CodeSymbolVO {

    private Long id;
    private String pointId;
    private Long repoId;
    private String commitSha;
    private String filePath;
    private String language;
    private String symbolType;
    private String symbolName;
    private String qualifiedName;
    private String signature;
    private List<String> annotations;
    private List<String> calledSymbols;
    private Integer startLine;
    private Integer endLine;
    private String content;
}

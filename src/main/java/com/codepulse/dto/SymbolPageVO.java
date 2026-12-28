package com.codepulse.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * 仓库隔离版本下的 AST 代码符号分页查询视图对象。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SymbolPageVO {

    private Long repoId;
    private String repoKey;
    private String commitSha;
    private long total;
    private int page;
    private int size;
    private Map<String, Long> languageStats;
    private List<CodeSymbolVO> items;
}

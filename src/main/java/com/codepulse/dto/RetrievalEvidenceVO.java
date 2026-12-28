package com.codepulse.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 混合检索召回证据与四维得分明细视图。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RetrievalEvidenceVO {

    private String pointId;
    private String filePath;
    private String fileName;
    private String language;
    private String symbolType;
    private String symbolName;
    private String qualifiedName;
    private String signature;
    private List<String> annotations;
    private List<String> calledSymbols;
    private int startLine;
    private int endLine;
    private String citationTag;
    private Double vectorScore;
    private Integer vectorRank;
    private Double keywordScore;
    private Integer keywordRank;
    private double rrfScore;
    private Double rerankScore;
    private List<String> recallSources;
    private String snippetPreview;
}

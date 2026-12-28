package com.codepulse.service.retrieval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 混合检索统一候选代码切片模型（承载双路召回分数、RRF 融合分与 Rerank 精排分）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RetrievedCodeCandidate {

    /**
     * 对应 Qdrant Point UUID 与 {@code cp_code_symbol.point_id}。
     */
    private String pointId;

    /**
     * 所属仓库主键 ID。
     */
    private Long repoId;

    /**
     * 所属 Commit SHA。
     */
    private String commitSha;

    /**
     * 仓库内 POSIX 相对文件路径。
     */
    private String filePath;

    /**
     * 源码语言。
     */
    private String language;

    /**
     * 符号类型（CLASS / METHOD / RECORD / SECTION 等）。
     */
    private String symbolType;

    /**
     * 短符号名。
     */
    private String symbolName;

    /**
     * 全限定符号名。
     */
    private String qualifiedName;

    /**
     * 完整类声明或方法签名。
     */
    private String signature;

    /**
     * 注解列表。
     */
    @Builder.Default
    private List<String> annotations = List.of();

    /**
     * 方法体内调用符号列表。
     */
    @Builder.Default
    private List<String> calledSymbols = List.of();

    /**
     * 起始行号（1-based，含）。
     */
    private int startLine;

    /**
     * 结束行号（1-based，含）。
     */
    private int endLine;

    /**
     * 精确行号范围对应的源码原文。
     */
    private String content;

    /**
     * Qdrant 语义向量相似度得分（未从向量路召回时为 {@code null}）。
     */
    private Double vectorScore;

    /**
     * 向量路 1-based 排名（未命中时为 {@code null}）。
     */
    private Integer vectorRank;

    /**
     * 精确符号 + BM25 关键词检索得分（未从关键词路召回时为 {@code null}）。
     */
    private Double keywordScore;

    /**
     * 关键词路 1-based 排名（未命中时为 {@code null}）。
     */
    private Integer keywordRank;

    /**
     * RRF 融合得分。
     */
    private double rrfScore;

    /**
     * 硅基流动 Rerank 精排相关度得分（0.0 ~ 1.0）。
     */
    private Double rerankScore;

    /**
     * 召回来源集合（如 {@code VECTOR}、{@code KEYWORD}）。
     */
    @Builder.Default
    private Set<String> recallSources = new LinkedHashSet<>();

    /**
     * 构建唯一精确行号引用标签（格式：{@code [filePath:Lstart-Lend]}）。
     *
     * @return 标准精确行号引用标签
     */
    public String buildCitationTag() {
        return "[" + filePath + ":L" + startLine + "-L" + endLine + "]";
    }

    /**
     * 提取短文件名（如 {@code ApiTokenInterceptor.java}）。
     *
     * @return 文件名
     */
    public String extractFileName() {
        if (filePath == null || filePath.isBlank()) {
            return "";
        }
        int idx = filePath.lastIndexOf('/');
        return idx >= 0 ? filePath.substring(idx + 1) : filePath;
    }

    /**
     * 构建用于 Rerank 模型打分的结构化文档文本（附加路径、符号签名、注解与调用符号元信息）。
     *
     * @param maxChars 最大字符数上限
     * @return 规范化文本
     */
    public String buildRerankDocument(int maxChars) {
        StringBuilder sb = new StringBuilder();
        sb.append("File: ").append(filePath).append(" (L").append(startLine).append("-L").append(endLine).append(")\n");
        sb.append("Language: ").append(language).append(" | Type: ").append(symbolType).append('\n');
        if (qualifiedName != null && !qualifiedName.isBlank()) {
            sb.append("Symbol: ").append(qualifiedName).append('\n');
        }
        if (signature != null && !signature.isBlank()) {
            sb.append("Signature: ").append(signature).append('\n');
        }
        if (annotations != null && !annotations.isEmpty()) {
            sb.append("Annotations: ").append(String.join(", ", annotations)).append('\n');
        }
        if (calledSymbols != null && !calledSymbols.isEmpty()) {
            sb.append("Calls: ").append(String.join(", ", calledSymbols.stream().limit(20).toList())).append('\n');
        }
        sb.append("Code:\n").append(content == null ? "" : content);
        if (sb.length() > maxChars) {
            return sb.substring(0, maxChars);
        }
        return sb.toString();
    }
}

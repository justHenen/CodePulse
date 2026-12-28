package com.codepulse.service.parser;

import com.codepulse.enums.SymbolType;

import java.util.List;

/**
 * AST 或多语言结构化切分产出的单个代码符号/片段模型。
 *
 * @param filePath      仓库内 POSIX 相对文件路径
 * @param language      源码语言标识
 * @param symbolType    符号类型（类、接口、枚举、记录、方法、构造器、文档章节或通用切片）
 * @param symbolName    短符号名
 * @param qualifiedName 全限定符号名
 * @param signature     完整类或方法签名
 * @param annotations   注解清单
 * @param calledSymbols 方法体内调用符号清单
 * @param startLine     起始行号（1-based，含）
 * @param endLine       结束行号（1-based，含）
 * @param content       对应精确行号范围的源码原文
 */
public record ParsedCodeChunk(
        String filePath,
        String language,
        SymbolType symbolType,
        String symbolName,
        String qualifiedName,
        String signature,
        List<String> annotations,
        List<String> calledSymbols,
        int startLine,
        int endLine,
        String content
) {

    /**
     * 构造附带文件路径、符号签名、注解与调用上下文的富文本向量化输入，并按上限截断防超长报错。
     *
     * @param maxChars 最大字符数上限
     * @return 送入 Embedding 模型的结构化代码文本
     */
    public String buildEmbeddingText(int maxChars) {
        int limit = Math.max(512, maxChars);
        StringBuilder sb = new StringBuilder();
        sb.append("File: ").append(filePath).append(" [L").append(startLine).append("-L").append(endLine).append("]\n");
        sb.append("Language: ").append(language).append(" | Type: ").append(symbolType.name()).append('\n');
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
            sb.append("Calls: ").append(String.join(", ", calledSymbols)).append('\n');
        }
        sb.append("---\n");
        if (content != null) {
            sb.append(content);
        }
        if (sb.length() <= limit) {
            return sb.toString();
        }
        return sb.substring(0, limit);
    }
}

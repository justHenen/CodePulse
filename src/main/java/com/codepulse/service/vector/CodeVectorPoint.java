package com.codepulse.service.vector;

import java.util.List;

/**
 * 写入 Qdrant 向量数据库的单个代码切片点位模型。
 *
 * @param pointId       幂等 UUID 点位主键（与 {@code cp_code_symbol.point_id} 一一对应）
 * @param vector        Embedding 浮点向量
 * @param repoId        仓库主键 ID（隔离字段）
 * @param repoKey       规范仓库名（{@code owner/repo}）
 * @param commitSha     Commit SHA（多版本隔离字段）
 * @param filePath      POSIX 相对文件路径
 * @param language      源码语言
 * @param symbolType    符号类型
 * @param symbolName    短符号名
 * @param qualifiedName 全限定符号名
 * @param signature     完整声明签名
 * @param annotations   注解列表
 * @param calledSymbols 调用符号列表
 * @param startLine     起始行号（1-based）
 * @param endLine       结束行号（1-based）
 * @param content       源码正文（截断保护后用于检索召回展示）
 */
public record CodeVectorPoint(
        String pointId,
        float[] vector,
        Long repoId,
        String repoKey,
        String commitSha,
        String filePath,
        String language,
        String symbolType,
        String symbolName,
        String qualifiedName,
        String signature,
        List<String> annotations,
        List<String> calledSymbols,
        int startLine,
        int endLine,
        String content
) {
}

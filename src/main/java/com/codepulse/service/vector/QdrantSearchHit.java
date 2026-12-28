package com.codepulse.service.vector;

import java.util.List;

/**
 * Qdrant 语义向量检索单条命中结果。
 *
 * @param pointId       向量点位 UUID
 * @param score         Cosine 语义相似度得分
 * @param repoId        仓库主键 ID（隔离校验字段）
 * @param repoKey       仓库规范标识
 * @param commitSha     Commit SHA（版本隔离字段）
 * @param filePath      仓库内 POSIX 相对文件路径
 * @param language      源码语言
 * @param symbolType    符号类型
 * @param symbolName    短符号名
 * @param qualifiedName 全限定符号名
 * @param signature     完整类声明或方法签名
 * @param annotations   注解列表
 * @param calledSymbols 调用符号列表
 * @param startLine     起始行号（1-based）
 * @param endLine       结束行号（1-based）
 * @param content       源码切片内容
 */
public record QdrantSearchHit(
        String pointId,
        double score,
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

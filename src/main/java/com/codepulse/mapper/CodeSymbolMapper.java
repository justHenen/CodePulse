package com.codepulse.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.codepulse.entity.CodeSymbol;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

/**
 * AST 代码符号与结构化切片表数据访问接口（{@code cp_code_symbol}）。
 * <p>
 * 所有查询均强制携带 {@code repoId + commitSha} 双重版本隔离条件，严禁跨仓库或跨 Commit 裸查。
 */
@Mapper
public interface CodeSymbolMapper extends BaseMapper<CodeSymbol> {

    /**
     * 批量插入代码符号切片记录（用于短事务内高速落库，减少数据库往返耗时）。
     *
     * @param symbols 待写入符号列表（非空）
     * @return 写入条数
     */
    @Insert("""
            <script>
            INSERT INTO cp_code_symbol (
                point_id, repo_id, commit_sha, file_path, language, symbol_type,
                symbol_name, qualified_name, signature, annotations, called_symbols,
                start_line, end_line, content, content_hash
            ) VALUES
            <foreach collection="symbols" item="s" separator=",">
                (
                    #{s.pointId}, #{s.repoId}, #{s.commitSha}, #{s.filePath}, #{s.language}, #{s.symbolType},
                    #{s.symbolName}, #{s.qualifiedName}, #{s.signature}, #{s.annotations}, #{s.calledSymbols},
                    #{s.startLine}, #{s.endLine}, #{s.content}, #{s.contentHash}
                )
            </foreach>
            </script>
            """)
    int insertBatch(@Param("symbols") List<CodeSymbol> symbols);

    /**
     * 按仓库与 Commit 隔离条件快速统计已入库符号条数（用于判断指定 Commit 索引是否已可用）。
     */
    @Select("""
            SELECT COUNT(*) FROM cp_code_symbol
            WHERE repo_id = #{repoId} AND commit_sha = #{commitSha}
            """)
    long countByRepoAndCommit(@Param("repoId") Long repoId,
                              @Param("commitSha") String commitSha);

    /**
     * 按仓库与 Commit 隔离条件统计满足筛选条件的符号总数。
     *
     * @param repoId     仓库主键 ID
     * @param commitSha  生效或指定的 Commit SHA
     * @param language   可选语言过滤
     * @param symbolType 可选符号类型过滤
     * @param keyword    可选符号名/路径关键字过滤
     * @return 符合条件的符号总数
     */
    @Select("""
            <script>
            SELECT COUNT(*) FROM cp_code_symbol
            WHERE repo_id = #{repoId} AND commit_sha = #{commitSha}
            <if test="language != null and language != ''">
              AND language = #{language}
            </if>
            <if test="symbolType != null and symbolType != ''">
              AND symbol_type = #{symbolType}
            </if>
            <if test="keyword != null and keyword != ''">
              AND (
                symbol_name LIKE CONCAT('%', #{keyword}, '%')
                OR qualified_name LIKE CONCAT('%', #{keyword}, '%')
                OR file_path LIKE CONCAT('%', #{keyword}, '%')
              )
            </if>
            </script>
            """)
    long countScopedSymbols(@Param("repoId") Long repoId,
                            @Param("commitSha") String commitSha,
                            @Param("language") String language,
                            @Param("symbolType") String symbolType,
                            @Param("keyword") String keyword);

    /**
     * 按仓库与 Commit 隔离条件分页查询已解析代码符号列表。
     *
     * @param repoId     仓库主键 ID
     * @param commitSha  生效或指定的 Commit SHA
     * @param language   可选语言过滤
     * @param symbolType 可选符号类型过滤
     * @param keyword    可选符号名/路径关键字过滤
     * @param offset     分页偏移量
     * @param limit      单页条数
     * @return 代码符号列表
     */
    @Select("""
            <script>
            SELECT id, point_id, repo_id, commit_sha, file_path, language, symbol_type,
                   symbol_name, qualified_name, signature, annotations, called_symbols,
                   start_line, end_line, content, content_hash, created_at
            FROM cp_code_symbol
            WHERE repo_id = #{repoId} AND commit_sha = #{commitSha}
            <if test="language != null and language != ''">
              AND language = #{language}
            </if>
            <if test="symbolType != null and symbolType != ''">
              AND symbol_type = #{symbolType}
            </if>
            <if test="keyword != null and keyword != ''">
              AND (
                symbol_name LIKE CONCAT('%', #{keyword}, '%')
                OR qualified_name LIKE CONCAT('%', #{keyword}, '%')
                OR file_path LIKE CONCAT('%', #{keyword}, '%')
              )
            </if>
            ORDER BY file_path ASC, start_line ASC, id ASC
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<CodeSymbol> selectScopedSymbolsPage(@Param("repoId") Long repoId,
                                             @Param("commitSha") String commitSha,
                                             @Param("language") String language,
                                             @Param("symbolType") String symbolType,
                                             @Param("keyword") String keyword,
                                             @Param("offset") int offset,
                                             @Param("limit") int limit);

    /**
     * 统计指定仓库与 Commit 下各语言的符号切片分布。
     *
     * @param repoId    仓库主键 ID
     * @param commitSha Commit SHA
     * @return 包含 {@code language} 与 {@code cnt} 键的统计行列表
     */
    @Select("""
            SELECT language, COUNT(*) AS cnt
            FROM cp_code_symbol
            WHERE repo_id = #{repoId} AND commit_sha = #{commitSha}
            GROUP BY language
            ORDER BY cnt DESC
            """)
    List<Map<String, Object>> countLanguageStats(@Param("repoId") Long repoId,
                                                 @Param("commitSha") String commitSha);

    /**
     * 按仓库与 Commit 强制隔离条件，基于精确符号名、全限定名、注解、文件路径与签名召回候选切片。
     *
     * @param repoId    仓库主键 ID（必填）
     * @param commitSha Commit SHA（必填）
     * @param language  可选语言过滤
     * @param terms     非空查询词/代码标识符列表
     * @param limit     返回条数上限
     * @return 候选代码符号列表
     */
    @Select("""
            <script>
            SELECT id, point_id, repo_id, commit_sha, file_path, language, symbol_type,
                   symbol_name, qualified_name, signature, annotations, called_symbols,
                   start_line, end_line, content, content_hash, created_at
            FROM cp_code_symbol
            WHERE repo_id = #{repoId} AND commit_sha = #{commitSha}
            <if test="language != null and language != ''">
              AND language = #{language}
            </if>
            AND (
              <foreach collection="terms" item="term" separator=" OR ">
                symbol_name LIKE CONCAT('%', #{term}, '%')
                OR qualified_name LIKE CONCAT('%', #{term}, '%')
                OR annotations LIKE CONCAT('%', #{term}, '%')
                OR file_path LIKE CONCAT('%', #{term}, '%')
                OR signature LIKE CONCAT('%', #{term}, '%')
                OR called_symbols LIKE CONCAT('%', #{term}, '%')
              </foreach>
            )
            ORDER BY id ASC
            LIMIT #{limit}
            </script>
            """)
    List<CodeSymbol> selectExactSymbolCandidates(@Param("repoId") Long repoId,
                                                 @Param("commitSha") String commitSha,
                                                 @Param("language") String language,
                                                 @Param("terms") List<String> terms,
                                                 @Param("limit") int limit);

    /**
     * 按仓库与 Commit 强制隔离条件，利用 {@code FULLTEXT ... WITH PARSER ngram} 全文索引召回候选切片。
     *
     * @param repoId    仓库主键 ID（必填）
     * @param commitSha Commit SHA（必填）
     * @param language  可选语言过滤
     * @param queryText 全文检索查询语句
     * @param limit     返回条数上限
     * @return 按 MySQL 全文相关性倒序排列的候选代码符号列表
     */
    @Select("""
            <script>
            SELECT id, point_id, repo_id, commit_sha, file_path, language, symbol_type,
                   symbol_name, qualified_name, signature, annotations, called_symbols,
                   start_line, end_line, content, content_hash, created_at
            FROM cp_code_symbol
            WHERE repo_id = #{repoId} AND commit_sha = #{commitSha}
            <if test="language != null and language != ''">
              AND language = #{language}
            </if>
              AND MATCH(symbol_name, qualified_name, signature, content)
                  AGAINST(#{queryText} IN NATURAL LANGUAGE MODE) > 0
            ORDER BY MATCH(symbol_name, qualified_name, signature, content)
                     AGAINST(#{queryText} IN NATURAL LANGUAGE MODE) DESC
            LIMIT #{limit}
            </script>
            """)
    List<CodeSymbol> selectFulltextCandidates(@Param("repoId") Long repoId,
                                              @Param("commitSha") String commitSha,
                                              @Param("language") String language,
                                              @Param("queryText") String queryText,
                                              @Param("limit") int limit);

    /**
     * 按仓库与 Commit 强制隔离条件查询指定安全相对路径下的全部已索引符号（用于受控源码白名单校验与降级重建）。
     *
     * @param repoId    仓库主键 ID（必填）
     * @param commitSha Commit SHA（必填）
     * @param filePath  规范 POSIX 相对路径
     * @return 该文件对应的已索引符号列表（按起始行号升序）
     */
    @Select("""
            SELECT id, point_id, repo_id, commit_sha, file_path, language, symbol_type,
                   symbol_name, qualified_name, signature, annotations, called_symbols,
                   start_line, end_line, content, content_hash, created_at
            FROM cp_code_symbol
            WHERE repo_id = #{repoId} AND commit_sha = #{commitSha} AND file_path = #{filePath}
            ORDER BY start_line ASC, end_line DESC, id ASC
            """)
    List<CodeSymbol> selectByRepoCommitAndFilePath(@Param("repoId") Long repoId,
                                                   @Param("commitSha") String commitSha,
                                                   @Param("filePath") String filePath);

    /**
     * 按仓库与 Commit 强制隔离条件，定位与 PR 变更行号区间重叠的 AST 类/方法符号。
     *
     * @param repoId    仓库主键 ID（必填）
     * @param commitSha Commit SHA（必填）
     * @param filePath  变更文件相对路径
     * @param startLine 变更起始行（1-based）
     * @param endLine   变更结束行（1-based）
     * @return 与变更行区间重叠的符号列表
     */
    @Select("""
            SELECT id, point_id, repo_id, commit_sha, file_path, language, symbol_type,
                   symbol_name, qualified_name, signature, annotations, called_symbols,
                   start_line, end_line, content, content_hash, created_at
            FROM cp_code_symbol
            WHERE repo_id = #{repoId} AND commit_sha = #{commitSha}
              AND file_path = #{filePath}
              AND start_line <= #{endLine} AND end_line >= #{startLine}
            ORDER BY (end_line - start_line) ASC, start_line ASC
            LIMIT 20
            """)
    List<CodeSymbol> selectOverlappingSymbols(@Param("repoId") Long repoId,
                                              @Param("commitSha") String commitSha,
                                              @Param("filePath") String filePath,
                                              @Param("startLine") int startLine,
                                              @Param("endLine") int endLine);

    /**
     * 按仓库与 Commit 强制隔离条件，基于 {@code called_symbols} 反查调用了目标变更方法的上游调用方（Callers）。
     *
     * @param repoId        仓库主键 ID（必填）
     * @param commitSha     Commit SHA（必填）
     * @param targetSymbols 变更方法名或符号片段列表（非空）
     * @param limit         返回条数上限
     * @return 调用方符号列表
     */
    @Select("""
            <script>
            SELECT id, point_id, repo_id, commit_sha, file_path, language, symbol_type,
                   symbol_name, qualified_name, signature, annotations, called_symbols,
                   start_line, end_line, content, content_hash, created_at
            FROM cp_code_symbol
            WHERE repo_id = #{repoId} AND commit_sha = #{commitSha}
              AND called_symbols IS NOT NULL AND called_symbols != '' AND called_symbols != '[]'
              AND (
                <foreach collection="targetSymbols" item="sym" separator=" OR ">
                  called_symbols LIKE CONCAT('%', #{sym}, '%')
                </foreach>
              )
            ORDER BY id ASC
            LIMIT #{limit}
            </script>
            """)
    List<CodeSymbol> selectCallerSymbols(@Param("repoId") Long repoId,
                                         @Param("commitSha") String commitSha,
                                         @Param("targetSymbols") List<String> targetSymbols,
                                         @Param("limit") int limit);

    /**
     * 按仓库与 Commit 强制隔离条件，正向查询被调用方法或类定义（Callees）。
     *
     * @param repoId      仓库主键 ID（必填）
     * @param commitSha   Commit SHA（必填）
     * @param calleeNames 被调用方法短名列表（非空）
     * @param limit       返回条数上限
     * @return 被调用方符号定义列表
     */
    @Select("""
            <script>
            SELECT id, point_id, repo_id, commit_sha, file_path, language, symbol_type,
                   symbol_name, qualified_name, signature, annotations, called_symbols,
                   start_line, end_line, content, content_hash, created_at
            FROM cp_code_symbol
            WHERE repo_id = #{repoId} AND commit_sha = #{commitSha}
              AND symbol_name IN
              <foreach collection="calleeNames" item="name" open="(" separator="," close=")">
                #{name}
              </foreach>
            ORDER BY file_path ASC, start_line ASC
            LIMIT #{limit}
            </script>
            """)
    List<CodeSymbol> selectCalleeSymbols(@Param("repoId") Long repoId,
                                         @Param("commitSha") String commitSha,
                                         @Param("calleeNames") List<String> calleeNames,
                                         @Param("limit") int limit);

    /**
     * 按仓库与 Commit 强制隔离条件，召回关键配置类与配置文件切片（用于事务、线程池、鉴权、数据库约束联动审查）。
     *
     * @param repoId    仓库主键 ID（必填）
     * @param commitSha Commit SHA（必填）
     * @param limit     返回条数上限
     * @return 关联配置切片列表
     */
    @Select("""
            SELECT id, point_id, repo_id, commit_sha, file_path, language, symbol_type,
                   symbol_name, qualified_name, signature, annotations, called_symbols,
                   start_line, end_line, content, content_hash, created_at
            FROM cp_code_symbol
            WHERE repo_id = #{repoId} AND commit_sha = #{commitSha}
              AND (
                language IN ('yaml', 'sql')
                OR file_path LIKE '%Config%'
                OR file_path LIKE '%Interceptor%'
                OR annotations LIKE '%Configuration%'
                OR annotations LIKE '%EnableAsync%'
              )
            ORDER BY file_path ASC, start_line ASC
            LIMIT #{limit}
            """)
    List<CodeSymbol> selectRelatedConfigSymbols(@Param("repoId") Long repoId,
                                                @Param("commitSha") String commitSha,
                                                @Param("limit") int limit);
}

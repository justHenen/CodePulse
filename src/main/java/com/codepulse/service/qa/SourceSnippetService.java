package com.codepulse.service.qa;

import com.codepulse.dto.SourceLineVO;
import com.codepulse.dto.SourceSnippetVO;
import com.codepulse.entity.CodeSymbol;
import com.codepulse.entity.RepoProject;
import com.codepulse.exception.BusinessException;
import com.codepulse.mapper.CodeSymbolMapper;
import com.codepulse.mapper.RepoProjectMapper;
import com.codepulse.util.PathSafetyUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * 受控源码片段与精确行号高亮查看服务。
 * <p>
 * 强制执行四重安全防线：
 * <ol>
 *     <li>严格按 {@code repoId + commitSha} 双键物理隔离；</li>
 *     <li>通过 {@link PathSafetyUtils#normalizeSafeRepoRelativePath(String)} 拦截全部路径穿越、绝对路径与非法字符；</li>
 *     <li>通过 {@code cp_code_symbol} 白名单校验目标文件确属当前隔离版本的已索引安全源码；</li>
 *     <li>绝不访问宿主机本地磁盘，直接基于 MySQL 隔离符号表切片按精确行号重建源码窗口。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SourceSnippetService {

    private static final int DEFAULT_CONTEXT_LINES = 20;
    private static final int MAX_CONTEXT_LINES = 100;
    private static final int MAX_RETURN_LINES = 400;

    private final RepoProjectMapper repoProjectMapper;
    private final CodeSymbolMapper codeSymbolMapper;

    /**
     * 获取指定仓库与版本下受控源码文件的行号窗口片段及高亮标记。
     *
     * @param repoId       仓库主键 ID
     * @param filePath     仓库内安全相对路径
     * @param commitSha    可选 Commit SHA（留空取仓库生效版本）
     * @param startLine    可选高亮起始行（1-based，默认 1）
     * @param endLine      可选高亮结束行（1-based，默认等于 {@code startLine}）
     * @param contextLines 可选前后扩展上下文行数（0 ~ 100，默认 20）
     * @return 带精确行号与高亮状态的源码片段视图
     */
    public SourceSnippetVO getSourceSnippet(Long repoId,
                                            String filePath,
                                            String commitSha,
                                            Integer startLine,
                                            Integer endLine,
                                            Integer contextLines) {
        String safeFilePath = PathSafetyUtils.normalizeSafeRepoRelativePath(filePath);

        RepoProject repo = repoProjectMapper.selectById(repoId);
        if (repo == null) {
            throw new BusinessException(404, "未找到指定仓库: repoId=" + repoId);
        }
        String effectiveCommit = (commitSha != null && !commitSha.isBlank())
                ? commitSha.trim()
                : (repo.getActiveCommitSha() == null ? "" : repo.getActiveCommitSha().trim());
        if (effectiveCommit.isBlank()) {
            throw new BusinessException(400, "仓库 " + repo.getRepoKey() + " 尚未完成索引，无法查看源码");
        }

        // 白名单存在性校验：仅允许查看本次隔离版本中已通过安全过滤并入库的源码文件
        List<CodeSymbol> fileSymbols = codeSymbolMapper.selectByRepoCommitAndFilePath(repo.getId(), effectiveCommit, safeFilePath);
        if (fileSymbols == null || fileSymbols.isEmpty()) {
            throw new BusinessException(404, "指定版本下未找到受控源码文件: " + safeFilePath);
        }

        String language = fileSymbols.get(0).getLanguage();
        int safeContext = contextLines == null
                ? DEFAULT_CONTEXT_LINES
                : Math.max(0, Math.min(MAX_CONTEXT_LINES, contextLines));
        int requestedStart = startLine == null ? 1 : Math.max(1, startLine);
        int requestedEnd = endLine == null ? requestedStart : Math.max(requestedStart, endLine);

        return buildFromSymbols(
                repo, effectiveCommit, safeFilePath, language,
                fileSymbols, requestedStart, requestedEnd, safeContext
        );
    }

    private SourceSnippetVO buildFromSymbols(RepoProject repo,
                                             String commitSha,
                                             String filePath,
                                             String language,
                                             List<CodeSymbol> symbols,
                                             int requestedStart,
                                             int requestedEnd,
                                             int contextLines) {
        TreeMap<Integer, String> lineMap = new TreeMap<>();
        int maxLine = 1;
        for (CodeSymbol sym : symbols) {
            if (sym.getContent() == null) {
                continue;
            }
            int symStart = sym.getStartLine() != null && sym.getStartLine() > 0 ? sym.getStartLine() : 1;
            String[] split = sym.getContent().split("\\r?\\n", -1);
            for (int i = 0; i < split.length; i++) {
                int lineNo = symStart + i;
                lineMap.putIfAbsent(lineNo, split[i]);
                if (lineNo > maxLine) {
                    maxLine = lineNo;
                }
            }
            if (sym.getEndLine() != null && sym.getEndLine() > maxLine) {
                maxLine = sym.getEndLine();
            }
        }

        int hlStart = Math.min(requestedStart, maxLine);
        int hlEnd = Math.min(Math.max(hlStart, requestedEnd), maxLine);
        int winStart = Math.max(1, hlStart - contextLines);
        int winEnd = Math.min(maxLine, hlEnd + contextLines);
        if (winEnd - winStart + 1 > MAX_RETURN_LINES) {
            winEnd = winStart + MAX_RETURN_LINES - 1;
        }

        List<SourceLineVO> lines = new ArrayList<>();
        for (var entry : lineMap.subMap(winStart, true, winEnd, true).entrySet()) {
            int lineNo = entry.getKey();
            lines.add(SourceLineVO.builder()
                    .lineNumber(lineNo)
                    .content(entry.getValue())
                    .highlighted(lineNo >= hlStart && lineNo <= hlEnd)
                    .build());
        }

        int actualStart = lines.isEmpty() ? winStart : lines.get(0).getLineNumber();
        int actualEnd = lines.isEmpty() ? winEnd : lines.get(lines.size() - 1).getLineNumber();

        return SourceSnippetVO.builder()
                .repoId(repo.getId())
                .repoKey(repo.getRepoKey())
                .commitSha(commitSha)
                .filePath(filePath)
                .language(language)
                .totalLines(maxLine)
                .windowStartLine(actualStart)
                .windowEndLine(actualEnd)
                .highlightStartLine(hlStart)
                .highlightEndLine(hlEnd)
                .sourceOrigin("SYMBOL_TABLE")
                .lines(lines)
                .build();
    }
}

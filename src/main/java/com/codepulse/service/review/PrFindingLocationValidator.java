package com.codepulse.service.review;

import com.codepulse.dto.PrReviewFindingVO;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * PR 审查缺陷位置白名单校验器。
 * <p>
 * 仅保留满足以下两个条件的缺陷，过滤大模型凭空编造的虚假文件或越界行号：
 * <ol>
 *     <li>{@code filePath} 经规范化后必须命中本次 PR 中未跳过（{@code !file.skipped()}）的变更文件；</li>
 *     <li>{@code [startLine, endLine]} 必须与该文件至少一个 {@link UnifiedDiffParser.DiffHunk} 的新文件行范围（含上下文行）存在交集。</li>
 * </ol>
 */
@Slf4j
public class PrFindingLocationValidator {

    /**
     * 对解析后的缺陷列表执行 Diff 文件与行号范围白名单过滤。
     *
     * @param findings  模型输出的原始缺陷列表
     * @param diffFiles 本次 PR 解析后的变更文件列表
     * @return 校验结果（包含保留缺陷与被过滤数量）
     */
    public ValidationResult validate(List<PrReviewFindingVO> findings,
                                     List<UnifiedDiffParser.ParsedDiffFile> diffFiles) {
        if (findings == null || findings.isEmpty()) {
            return new ValidationResult(List.of(), 0);
        }

        Map<String, UnifiedDiffParser.ParsedDiffFile> allowedFiles = indexAllowedDiffFiles(diffFiles);
        List<PrReviewFindingVO> validFindings = new ArrayList<>(findings.size());
        int droppedCount = 0;

        for (PrReviewFindingVO finding : findings) {
            if (finding == null) {
                droppedCount++;
                continue;
            }
            String normalizedPath = normalizePath(finding.getFilePath());
            UnifiedDiffParser.ParsedDiffFile diffFile = allowedFiles.get(normalizedPath);
            if (diffFile == null) {
                droppedCount++;
                log.warn("丢弃位置非法 PR 缺陷（文件不在本次未跳过 Diff 中）: filePath={}, title={}",
                        finding.getFilePath(), finding.getTitle());
                continue;
            }
            int startLine = finding.getStartLine();
            int endLine = finding.getEndLine();
            if (startLine < 1 || endLine < startLine || !intersectsAnyHunk(diffFile.hunks(), startLine, endLine)) {
                droppedCount++;
                log.warn("丢弃位置非法 PR 缺陷（行号与 Diff Hunk 无交集）: filePath={}, lines=[{}, {}], title={}",
                        normalizedPath, startLine, endLine, finding.getTitle());
                continue;
            }
            validFindings.add(finding);
        }

        if (droppedCount > 0) {
            log.warn("PR 审查缺陷位置校验共过滤 {} 条位置非法缺陷（保留 {} 条）", droppedCount, validFindings.size());
        }
        return new ValidationResult(validFindings, droppedCount);
    }

    private Map<String, UnifiedDiffParser.ParsedDiffFile> indexAllowedDiffFiles(
            List<UnifiedDiffParser.ParsedDiffFile> diffFiles) {
        Map<String, UnifiedDiffParser.ParsedDiffFile> map = new HashMap<>();
        if (diffFiles == null || diffFiles.isEmpty()) {
            return map;
        }
        for (UnifiedDiffParser.ParsedDiffFile file : diffFiles) {
            if (file == null || file.skipped()) {
                continue;
            }
            String normalized = normalizePath(file.filePath());
            if (!normalized.isBlank()) {
                map.put(normalized, file);
            }
        }
        return map;
    }

    private boolean intersectsAnyHunk(List<UnifiedDiffParser.DiffHunk> hunks, int findingStart, int findingEnd) {
        if (hunks == null || hunks.isEmpty()) {
            return false;
        }
        for (UnifiedDiffParser.DiffHunk hunk : hunks) {
            if (hunk == null) {
                continue;
            }
            int hunkStart;
            int hunkEnd;
            if (hunk.newLineCount() <= 0) {
                // 纯删除 hunk（newLineCount == 0）在新文件中没有新增行或上下文行：
                // - 若 newStartLine <= 0（例如整文件删除 @@ -1,N +0,0 @@ 或文件头部无上下文删除），按 [1, 1] 锚定；
                // - 否则按删除发生位置紧邻的新文件行区间 [newStartLine, newStartLine + 1] 判定。
                // 这样既避免误杀“误删鉴权校验 / finally 清理逻辑”等真实缺陷，也能拦住明显越界的编造行号。
                if (hunk.newStartLine() <= 0) {
                    hunkStart = 1;
                    hunkEnd = 1;
                } else {
                    hunkStart = hunk.newStartLine();
                    hunkEnd = hunk.newStartLine() + 1;
                }
            } else {
                // 正常 hunk 覆盖的新文件闭区间（包含 ADD 行与 CONTEXT 上下文行）
                hunkStart = Math.max(1, hunk.newStartLine());
                hunkEnd = hunkStart + hunk.newLineCount() - 1;
            }

            if (findingStart <= hunkEnd && findingEnd >= hunkStart) {
                return true;
            }
        }
        return false;
    }

    /**
     * 规范化仓库内相对文件路径，统一分隔符并拒绝路径穿越、协议头、盘符与空字节。
     *
     * @param rawPath 原始路径
     * @return 规范化后的相对路径；非法或空白时返回空字符串
     */
    public static String normalizePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return "";
        }
        String clean = rawPath.trim().replace('\\', '/');
        while (clean.startsWith("./") || clean.startsWith("/")) {
            clean = clean.startsWith("./") ? clean.substring(2) : clean.substring(1);
        }
        if (clean.isBlank()
                || clean.contains("..")
                || clean.contains("://")
                || clean.matches("^[A-Za-z]:.*")
                || clean.indexOf('\0') >= 0) {
            return "";
        }
        return clean.length() <= 512 ? clean : clean.substring(0, 512);
    }

    /**
     * 缺陷位置校验结果。
     *
     * @param validFindings 通过 Diff 白名单校验的缺陷列表
     * @param droppedCount  因路径或行号无法核实被过滤的缺陷数量
     */
    public record ValidationResult(List<PrReviewFindingVO> validFindings, int droppedCount) {
    }
}

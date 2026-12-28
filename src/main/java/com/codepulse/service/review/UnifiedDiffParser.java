package com.codepulse.service.review;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GitHub PR Unified Diff 解析器。
 * <p>
 * 解析每个变更文件的 {@code @@ -oldStart,oldCount +newStart,newCount @@} Hunk 头与逐行增删上下文，
 * 精确计算旧版本与新版本的变更行号范围，并从新增代码行中抽取候选调用符号与配置键以驱动上下文增强召回。
 */
@Component
public class UnifiedDiffParser {

    /**
     * 标准 Unified Diff Hunk 头正则表达式。
     */
    private static final Pattern HUNK_HEADER_PATTERN = Pattern.compile(
            "^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@(?:\\s*(.*))?$"
    );

    /**
     * 提取新增代码行中的方法调用表达式（如 {@code orderMapper.insert(} 或 {@code validateToken(}）。
     */
    private static final Pattern METHOD_CALL_PATTERN = Pattern.compile(
            "\\b(?:[A-Za-z_][A-Za-z0-9_]*\\.)?([A-Za-z_][A-Za-z0-9_]*)\\s*\\("
    );

    /**
     * 提取注解引用（如 {@code @Transactional}、{@code @Value}、{@code @Async}）。
     */
    private static final Pattern ANNOTATION_PATTERN = Pattern.compile("@([A-Za-z_][A-Za-z0-9_]*)");

    private static final Set<String> CONTROL_KEYWORDS = Set.of(
            "if", "for", "while", "switch", "catch", "synchronized", "return", "throw", "new",
            "super", "this", "assert", "try", "else", "case", "record", "sizeof"
    );

    private static final Set<String> IGNORED_LOCK_FILES = Set.of(
            "package-lock.json", "yarn.lock", "pnpm-lock.yaml", "poetry.lock", "cargo.lock", "go.sum"
    );

    /**
     * 批量解析 PR 全部变更文件的 Unified Diff 补丁。
     *
     * @param rawFiles GitHub API 返回的原始变更文件列表
     * @return 结构化解析后的变更文件集合
     */
    public List<ParsedDiffFile> parseFiles(List<GitHubPrClient.GitHubPrFile> rawFiles) {
        if (rawFiles == null || rawFiles.isEmpty()) {
            return List.of();
        }
        List<ParsedDiffFile> result = new ArrayList<>(rawFiles.size());
        for (GitHubPrClient.GitHubPrFile raw : rawFiles) {
            if (raw == null || raw.filename() == null || raw.filename().isBlank()) {
                continue;
            }
            result.add(parseSingleFile(raw));
        }
        return result;
    }

    /**
     * 解析单个变更文件的 Unified Diff 补丁。
     *
     * @param raw 原始变更文件对象
     * @return 结构化 Diff 文件视图
     */
    public ParsedDiffFile parseSingleFile(GitHubPrClient.GitHubPrFile raw) {
        String filename = raw.filename().replace('\\', '/').trim();
        String lowerName = filename.toLowerCase(Locale.ROOT);
        String baseName = lowerName.contains("/") ? lowerName.substring(lowerName.lastIndexOf('/') + 1) : lowerName;
        boolean skippedNoise = IGNORED_LOCK_FILES.contains(baseName)
                || lowerName.endsWith(".min.js")
                || lowerName.endsWith(".min.css")
                || lowerName.endsWith(".map");

        String patch = raw.patch() == null ? "" : raw.patch();
        if (skippedNoise || patch.isBlank()) {
            return new ParsedDiffFile(
                    filename,
                    raw.previousFilename(),
                    raw.status(),
                    raw.additions(),
                    raw.deletions(),
                    detectLanguage(filename),
                    patch,
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(),
                    skippedNoise || patch.isBlank()
            );
        }

        List<DiffHunk> hunks = new ArrayList<>();
        List<LineRange> oldChangedRanges = new ArrayList<>();
        List<LineRange> newChangedRanges = new ArrayList<>();
        Set<String> referencedSymbols = new LinkedHashSet<>();

        String[] lines = patch.split("\\r?\\n");
        int oldStart = 0;
        int oldCount = 0;
        int newStart = 0;
        int newCount = 0;
        String hunkHeaderContext = "";
        int currentOldLine = 0;
        int currentNewLine = 0;
        List<DiffLine> currentLines = null;

        int hunkMinOld = Integer.MAX_VALUE;
        int hunkMaxOld = 0;
        int hunkMinNew = Integer.MAX_VALUE;
        int hunkMaxNew = 0;

        for (String line : lines) {
            Matcher matcher = HUNK_HEADER_PATTERN.matcher(line);
            if (matcher.matches()) {
                if (currentLines != null) {
                    hunks.add(new DiffHunk(oldStart, oldCount, newStart, newCount, hunkHeaderContext, List.copyOf(currentLines)));
                    recordRangeIfPresent(oldChangedRanges, hunkMinOld, hunkMaxOld);
                    recordRangeIfPresent(newChangedRanges, hunkMinNew, hunkMaxNew);
                }
                oldStart = Integer.parseInt(matcher.group(1));
                oldCount = matcher.group(2) != null ? Integer.parseInt(matcher.group(2)) : 1;
                newStart = Integer.parseInt(matcher.group(3));
                newCount = matcher.group(4) != null ? Integer.parseInt(matcher.group(4)) : 1;
                hunkHeaderContext = matcher.group(5) != null ? matcher.group(5).trim() : "";
                currentOldLine = oldStart;
                currentNewLine = newStart;
                currentLines = new ArrayList<>();
                hunkMinOld = Integer.MAX_VALUE;
                hunkMaxOld = 0;
                hunkMinNew = Integer.MAX_VALUE;
                hunkMaxNew = 0;
                continue;
            }
            if (currentLines == null || line.startsWith("\\ No newline at end of file")) {
                continue;
            }

            if (line.startsWith("+") && !line.startsWith("+++")) {
                String code = line.substring(1);
                currentLines.add(new DiffLine(DiffLineType.ADD, null, currentNewLine, code));
                hunkMinNew = Math.min(hunkMinNew, currentNewLine);
                hunkMaxNew = Math.max(hunkMaxNew, currentNewLine);
                extractReferencedSymbols(code, referencedSymbols);
                currentNewLine++;
            } else if (line.startsWith("-") && !line.startsWith("---")) {
                String code = line.substring(1);
                currentLines.add(new DiffLine(DiffLineType.DELETE, currentOldLine, null, code));
                hunkMinOld = Math.min(hunkMinOld, currentOldLine);
                hunkMaxOld = Math.max(hunkMaxOld, currentOldLine);
                currentOldLine++;
            } else {
                String code = line.startsWith(" ") ? line.substring(1) : line;
                currentLines.add(new DiffLine(DiffLineType.CONTEXT, currentOldLine, currentNewLine, code));
                currentOldLine++;
                currentNewLine++;
            }
        }

        if (currentLines != null) {
            hunks.add(new DiffHunk(oldStart, oldCount, newStart, newCount, hunkHeaderContext, List.copyOf(currentLines)));
            recordRangeIfPresent(oldChangedRanges, hunkMinOld, hunkMaxOld);
            recordRangeIfPresent(newChangedRanges, hunkMinNew, hunkMaxNew);
        }

        // 若某文件仅有新增行（例如插入到旧文件某位置），将对应新起始行映射进旧行号窗口以便查到包裹方法
        if (oldChangedRanges.isEmpty() && !hunks.isEmpty()) {
            for (DiffHunk h : hunks) {
                int anchor = Math.max(1, h.oldStartLine());
                oldChangedRanges.add(new LineRange(anchor, Math.max(anchor, anchor + Math.max(1, h.oldLineCount()) - 1)));
            }
        }

        return new ParsedDiffFile(
                filename,
                raw.previousFilename(),
                raw.status(),
                raw.additions(),
                raw.deletions(),
                detectLanguage(filename),
                patch,
                List.copyOf(hunks),
                List.copyOf(oldChangedRanges),
                List.copyOf(newChangedRanges),
                List.copyOf(referencedSymbols),
                false
        );
    }

    private void recordRangeIfPresent(List<LineRange> target, int minLine, int maxLine) {
        if (minLine <= maxLine && maxLine > 0) {
            target.add(new LineRange(minLine, maxLine));
        }
    }

    private void extractReferencedSymbols(String codeLine, Set<String> collector) {
        if (codeLine == null || codeLine.isBlank()) {
            return;
        }
        Matcher callMatcher = METHOD_CALL_PATTERN.matcher(codeLine);
        while (callMatcher.find()) {
            String methodName = callMatcher.group(1);
            if (methodName.length() >= 3 && !CONTROL_KEYWORDS.contains(methodName)) {
                collector.add(methodName);
            }
        }
        Matcher annMatcher = ANNOTATION_PATTERN.matcher(codeLine);
        while (annMatcher.find()) {
            collector.add("@" + annMatcher.group(1));
        }
    }

    private String detectLanguage(String filename) {
        String lower = filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".java")) return "java";
        if (lower.endsWith(".py")) return "python";
        if (lower.endsWith(".go")) return "go";
        if (lower.endsWith(".ts") || lower.endsWith(".tsx")) return "typescript";
        if (lower.endsWith(".js") || lower.endsWith(".jsx")) return "javascript";
        if (lower.endsWith(".yml") || lower.endsWith(".yaml")) return "yaml";
        if (lower.endsWith(".sql")) return "sql";
        if (lower.endsWith(".xml")) return "xml";
        if (lower.endsWith(".md")) return "markdown";
        if (lower.endsWith(".properties") || lower.endsWith(".conf")) return "config";
        return "other";
    }

    /**
     * Diff 单行类型枚举。
     */
    public enum DiffLineType {
        ADD, DELETE, CONTEXT
    }

    /**
     * 1-based 闭区间行号范围。
     */
    public record LineRange(int startLine, int endLine) {
    }

    /**
     * Diff 中单行变更视图。
     */
    public record DiffLine(DiffLineType type, Integer oldLineNumber, Integer newLineNumber, String content) {
    }

    /**
     * Unified Diff 单个 Hunk 区块。
     */
    public record DiffHunk(
            int oldStartLine,
            int oldLineCount,
            int newStartLine,
            int newLineCount,
            String headerContext,
            List<DiffLine> lines
    ) {
    }

    /**
     * 解析完成的 PR 单个变更文件。
     */
    public record ParsedDiffFile(
            String filePath,
            String previousFilePath,
            String status,
            int additions,
            int deletions,
            String language,
            String rawPatch,
            List<DiffHunk> hunks,
            List<LineRange> oldChangedRanges,
            List<LineRange> newChangedRanges,
            List<String> addedReferencedSymbols,
            boolean skipped
    ) {
        /**
         * 汇总旧/新文件变更行号最小起始行（用于覆盖查询 AST 符号）。
         */
        public int minChangedLine() {
            int min = Integer.MAX_VALUE;
            for (LineRange r : oldChangedRanges) {
                min = Math.min(min, r.startLine());
            }
            for (LineRange r : newChangedRanges) {
                min = Math.min(min, r.startLine());
            }
            return min == Integer.MAX_VALUE ? 1 : min;
        }

        /**
         * 汇总旧/新文件变更行号最大结束行（用于覆盖查询 AST 符号）。
         */
        public int maxChangedLine() {
            int max = 0;
            for (LineRange r : oldChangedRanges) {
                max = Math.max(max, r.endLine());
            }
            for (LineRange r : newChangedRanges) {
                max = Math.max(max, r.endLine());
            }
            return Math.max(1, max);
        }
    }
}

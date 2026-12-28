package com.codepulse.service.parser;

import com.codepulse.enums.SymbolType;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 通用多语言结构化切分器与 Java 解析失败兜底切分器。
 * <p>
 * 支持 Python / Go / TypeScript / JavaScript 的类与函数边界切分、Markdown 按标题章节切分，
 * 以及 YAML / SQL / XML / Properties 等配置文件的智能行窗口切分，所有切片均严格保留 1-based 精确起止行号。
 */
@Component
public class GenericCodeSplitter {

    private static final int DEFAULT_WINDOW_LINES = 80;
    private static final int DEFAULT_OVERLAP_LINES = 15;
    private static final int MAX_SECTION_LINES = 140;

    private static final Pattern MARKDOWN_HEADING = Pattern.compile("^(#{1,4})\\s+(.+?)\\s*#*$");
    private static final Pattern PYTHON_DEF = Pattern.compile("^(\\s*)(?:async\\s+)?(def|class)\\s+([A-Za-z_][\\w]*)");
    private static final Pattern GO_DECL = Pattern.compile("^(?:func\\s+(?:\\([^)]+\\)\\s*)?([A-Za-z_][\\w]*)|type\\s+([A-Za-z_][\\w]*)\\s+(struct|interface))");
    private static final Pattern TS_JS_DECL = Pattern.compile("^(?:export\\s+)?(?:default\\s+)?(?:declare\\s+)?(?:abstract\\s+)?(?:async\\s+)?(class|interface|function|type)\\s+([A-Za-z_$][\\w$]*)");
    private static final Pattern TS_JS_ARROW = Pattern.compile("^(?:export\\s+)?const\\s+([A-Za-z_$][\\w$]*)\\s*=\\s*(?:async\\s+)?(?:\\([^)]*\\)|[A-Za-z_$][\\w$]*)\\s*=>");

    /**
     * 对非 Java 或兜底源码执行结构化切分。
     *
     * @param filePath   仓库内 POSIX 相对文件路径
     * @param language   已识别语言标识
     * @param sourceCode 源码正文
     * @return 结构化代码切片列表
     */
    public List<ParsedCodeChunk> split(String filePath, String language, String sourceCode) {
        if (sourceCode == null || sourceCode.isBlank()) {
            return List.of();
        }
        List<String> lines = splitLines(sourceCode);
        return switch (language) {
            case "markdown" -> splitMarkdown(filePath, lines);
            case "python" -> splitPython(filePath, lines);
            case "go" -> splitGo(filePath, lines);
            case "typescript", "javascript" -> splitTsJs(filePath, language, lines);
            default -> splitByLineWindow(filePath, language, lines);
        };
    }

    private List<ParsedCodeChunk> splitMarkdown(String filePath, List<String> lines) {
        List<SectionMarker> markers = new ArrayList<>();
        boolean inCodeFence = false;
        for (int i = 0; i < lines.size(); i++) {
            String trimmed = lines.get(i).trim();
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                inCodeFence = !inCodeFence;
                continue;
            }
            if (!inCodeFence) {
                Matcher matcher = MARKDOWN_HEADING.matcher(trimmed);
                if (matcher.matches()) {
                    markers.add(new SectionMarker(i + 1, SymbolType.SECTION, matcher.group(2).trim(), trimmed, List.of()));
                }
            }
        }
        if (markers.isEmpty()) {
            return splitByLineWindow(filePath, "markdown", lines);
        }
        return buildSectionChunks(filePath, "markdown", lines, markers);
    }

    private List<ParsedCodeChunk> splitPython(String filePath, List<String> lines) {
        List<SectionMarker> markers = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            Matcher m = PYTHON_DEF.matcher(lines.get(i));
            if (m.find()) {
                int indent = m.group(1).length();
                if (indent > 4) {
                    continue;
                }
                String kind = m.group(2);
                String name = m.group(3);
                List<String> decorators = new ArrayList<>();
                int startLine = i + 1;
                int back = i - 1;
                while (back >= 0 && lines.get(back).trim().startsWith("@")) {
                    decorators.add(0, lines.get(back).trim());
                    startLine = back + 1;
                    back--;
                }
                SymbolType type = "class".equals(kind) ? SymbolType.CLASS : SymbolType.METHOD;
                markers.add(new SectionMarker(startLine, type, name, lines.get(i).trim(), decorators));
            }
        }
        if (markers.isEmpty()) {
            return splitByLineWindow(filePath, "python", lines);
        }
        return buildSectionChunks(filePath, "python", lines, markers);
    }

    private List<ParsedCodeChunk> splitGo(String filePath, List<String> lines) {
        List<SectionMarker> markers = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            Matcher m = GO_DECL.matcher(line);
            if (m.find()) {
                if (m.group(1) != null) {
                    markers.add(new SectionMarker(i + 1, SymbolType.METHOD, m.group(1), line.trim(), List.of()));
                } else if (m.group(2) != null) {
                    SymbolType type = "interface".equals(m.group(3)) ? SymbolType.INTERFACE : SymbolType.CLASS;
                    markers.add(new SectionMarker(i + 1, type, m.group(2), line.trim(), List.of()));
                }
            }
        }
        if (markers.isEmpty()) {
            return splitByLineWindow(filePath, "go", lines);
        }
        return buildSectionChunks(filePath, "go", lines, markers);
    }

    private List<ParsedCodeChunk> splitTsJs(String filePath, String language, List<String> lines) {
        List<SectionMarker> markers = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            Matcher m = TS_JS_DECL.matcher(line);
            if (m.find()) {
                String kind = m.group(1);
                String name = m.group(2);
                SymbolType type = switch (kind) {
                    case "class" -> SymbolType.CLASS;
                    case "interface", "type" -> SymbolType.INTERFACE;
                    default -> SymbolType.METHOD;
                };
                markers.add(new SectionMarker(i + 1, type, name, line.trim(), List.of()));
                continue;
            }
            Matcher arrow = TS_JS_ARROW.matcher(line);
            if (arrow.find()) {
                markers.add(new SectionMarker(i + 1, SymbolType.METHOD, arrow.group(1), line.trim(), List.of()));
            }
        }
        if (markers.isEmpty()) {
            return splitByLineWindow(filePath, language, lines);
        }
        return buildSectionChunks(filePath, language, lines, markers);
    }

    private List<ParsedCodeChunk> buildSectionChunks(String filePath,
                                                     String language,
                                                     List<String> lines,
                                                     List<SectionMarker> markers) {
        List<ParsedCodeChunk> chunks = new ArrayList<>();
        int totalLines = lines.size();

        // 若首个声明前存在有效头部内容（如 imports / 模块说明），补充前缀切片
        int firstStart = markers.get(0).startLine();
        if (firstStart > 1) {
            String preamble = sliceLines(lines, 1, firstStart - 1);
            if (!preamble.isBlank()) {
                String fileName = extractFileName(filePath);
                chunks.add(new ParsedCodeChunk(
                        filePath,
                        language,
                        SymbolType.CHUNK,
                        fileName + "#header",
                        filePath + "#L1-L" + (firstStart - 1),
                        fileName + " header",
                        List.of(),
                        List.of(),
                        1,
                        firstStart - 1,
                        preamble
                ));
            }
        }

        for (int idx = 0; idx < markers.size(); idx++) {
            SectionMarker current = markers.get(idx);
            int start = current.startLine();
            int end = (idx + 1 < markers.size()) ? Math.max(start, markers.get(idx + 1).startLine() - 1) : totalLines;
            while (end > start && lines.get(end - 1).isBlank()) {
                end--;
            }

            if (end - start + 1 <= MAX_SECTION_LINES) {
                chunks.add(new ParsedCodeChunk(
                        filePath,
                        language,
                        current.symbolType(),
                        current.name(),
                        filePath + "#" + current.name(),
                        truncate(current.signature(), 1000),
                        current.annotations(),
                        List.of(),
                        start,
                        end,
                        sliceLines(lines, start, end)
                ));
            } else {
                int cursor = start;
                while (cursor <= end) {
                    int winEnd = Math.min(end, cursor + DEFAULT_WINDOW_LINES - 1);
                    chunks.add(new ParsedCodeChunk(
                            filePath,
                            language,
                            current.symbolType(),
                            current.name(),
                            filePath + "#" + current.name(),
                            truncate(current.signature(), 1000),
                            current.annotations(),
                            List.of(),
                            cursor,
                            winEnd,
                            sliceLines(lines, cursor, winEnd)
                    ));
                    if (winEnd >= end) {
                        break;
                    }
                    cursor = Math.max(cursor + 1, winEnd - DEFAULT_OVERLAP_LINES + 1);
                }
            }
        }
        return chunks;
    }

    private List<ParsedCodeChunk> splitByLineWindow(String filePath, String language, List<String> lines) {
        List<ParsedCodeChunk> chunks = new ArrayList<>();
        int totalLines = lines.size();
        String fileName = extractFileName(filePath);

        int cursor = 1;
        while (cursor <= totalLines) {
            int rawEnd = Math.min(totalLines, cursor + DEFAULT_WINDOW_LINES - 1);
            int winEnd = rawEnd;
            // 在窗口尾部附近优先寻找空行作为自然断行边界，避免从配置块中间硬切
            if (rawEnd < totalLines) {
                int minBreak = Math.max(cursor + 20, rawEnd - 15);
                for (int probe = rawEnd; probe >= minBreak; probe--) {
                    if (lines.get(probe - 1).isBlank()) {
                        winEnd = probe;
                        break;
                    }
                }
            }
            String content = sliceLines(lines, cursor, winEnd);
            if (!content.isBlank()) {
                String label = fileName + "#L" + cursor + "-L" + winEnd;
                chunks.add(new ParsedCodeChunk(
                        filePath,
                        language,
                        SymbolType.CHUNK,
                        label,
                        filePath + "#L" + cursor + "-L" + winEnd,
                        filePath + " (" + language + ")",
                        List.of(),
                        List.of(),
                        cursor,
                        winEnd,
                        content
                ));
            }
            if (winEnd >= totalLines) {
                break;
            }
            cursor = Math.max(cursor + 1, winEnd - DEFAULT_OVERLAP_LINES + 1);
        }
        return chunks;
    }

    private List<String> splitLines(String sourceCode) {
        String normalized = sourceCode.replace("\r\n", "\n").replace("\r", "\n");
        String[] raw = normalized.split("\n", -1);
        List<String> lines = new ArrayList<>(raw.length);
        for (String line : raw) {
            lines.add(line);
        }
        return lines;
    }

    private String sliceLines(List<String> lines, int startLine, int endLine) {
        int from = Math.max(1, Math.min(startLine, lines.size()));
        int to = Math.max(from, Math.min(endLine, lines.size()));
        return String.join("\n", lines.subList(from - 1, to));
    }

    private String extractFileName(String filePath) {
        int slash = filePath.lastIndexOf('/');
        return slash >= 0 ? filePath.substring(slash + 1) : filePath;
    }

    private String truncate(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        return text.length() <= maxLen ? text : text.substring(0, maxLen - 3) + "...";
    }

    private record SectionMarker(
            int startLine,
            SymbolType symbolType,
            String name,
            String signature,
            List<String> annotations
    ) {
    }
}

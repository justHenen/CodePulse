package com.codepulse.service.review;

import com.codepulse.dto.SourceLineVO;
import com.codepulse.dto.SourceSnippetVO;
import com.codepulse.entity.CodeSymbol;
import com.codepulse.mapper.CodeSymbolMapper;
import com.codepulse.service.qa.SourceSnippetService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * PR 审查多步 Agent 工具规格注册与安全隔离执行器（基于 LangChain4j Tool Calling）。
 * <p>
 * 向主推理模型暴露 4 类只读、严格按 {@code repoId + commitSha} 物理隔离的代码探索工具：
 * <ol>
 *     <li>{@code lookup_method_callers}：反查指定变更方法的上游调用方（CALLER）；</li>
 *     <li>{@code lookup_method_callees}：正查指定被调用方法/组件的下游实现（CALLEE）；</li>
 *     <li>{@code lookup_related_configs}：检索关联配置、拦截器、线程池与 SQL 约束（RELATED_CONFIG）；</li>
 *     <li>{@code read_code_lines}：受控读取仓库内指定文件精确行号范围源码（防路径穿越）。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PrReviewToolExecutor {

    public static final String TOOL_LOOKUP_CALLERS = "lookup_method_callers";
    public static final String TOOL_LOOKUP_CALLEES = "lookup_method_callees";
    public static final String TOOL_LOOKUP_CONFIGS = "lookup_related_configs";
    public static final String TOOL_READ_CODE_LINES = "read_code_lines";

    private static final int MAX_ITEMS_PER_TOOL_CALL = 5;
    private static final int MAX_TOOL_RESULT_CHARS = 4_000;
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {
    };

    private final CodeSymbolMapper codeSymbolMapper;
    private final SourceSnippetService sourceSnippetService;
    private final ObjectMapper objectMapper;

    /**
     * 获取暴露给 LangChain4j {@code ChatRequest} 的 4 个 PR 审查只读工具定义。
     *
     * @return 工具规格列表
     */
    public List<ToolSpecification> getToolSpecifications() {
        ToolSpecification callersTool = ToolSpecification.builder()
                .name(TOOL_LOOKUP_CALLERS)
                .description("反查仓库中调用了指定方法或符号的上游调用方（Callers）源码与注解，用于核查调用契约、并发入口与事务传播边界。")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("symbolName", "需要反查上游调用方的方法名或符号名（如 deductStockAndSave、setTenantId）")
                        .required("symbolName")
                        .build())
                .build();

        ToolSpecification calleesTool = ToolSpecification.builder()
                .name(TOOL_LOOKUP_CALLEES)
                .description("正查 PR 变更代码所调用的下游方法或类（Callees）完整源码，用于核查隐藏的阻塞 HTTP IO、ThreadLocal、锁释放或 SQL 拼接风险。")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("symbolName", "被调用的方法名或类名（如 chargeBlocking、TenantContextHolder）")
                        .required("symbolName")
                        .build())
                .build();

        ToolSpecification configsTool = ToolSpecification.builder()
                .name(TOOL_LOOKUP_CONFIGS)
                .description("查询仓库关联配置、拦截器、线程池、安全鉴权或数据库建表脚本，用于判断全局事务、缓存或连接池配置约束。")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("keyword", "可选过滤关键字（如 interceptor、pool、security、config，可留空）")
                        .build())
                .build();

        ToolSpecification readLinesTool = ToolSpecification.builder()
                .name(TOOL_READ_CODE_LINES)
                .description("受控读取已索引仓库指定文件的精确行号区间源码（严格路径安全校验），用于核实变更周边上下文与完整方法实现。")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("filePath", "仓库内相对文件路径（如 src/main/java/com/demo/OrderService.java）")
                        .addIntegerProperty("startLine", "起始行号（1-based）")
                        .addIntegerProperty("endLine", "结束行号（1-based，单次建议不超过 80 行）")
                        .required("filePath", "startLine", "endLine")
                        .build())
                .build();

        return List.of(callersTool, calleesTool, configsTool, readLinesTool);
    }

    /**
     * 为已索引的真实 GitHub 仓库打开隔离的 Agent 工具执行会话。
     *
     * @param repoId    仓库主键 ID
     * @param commitSha 生效 Commit SHA
     * @return 工具会话上下文
     */
    public AgentToolSession openRepositorySession(Long repoId, String commitSha) {
        return openRepositorySession(repoId, commitSha, List.of());
    }

    /**
     * 为已索引的真实 GitHub 仓库打开隔离的 Agent 工具执行会话，并挂载当前 PR Diff 用于新增文件只读回退。
     *
     * @param repoId    仓库主键 ID
     * @param commitSha 生效 Commit SHA
     * @param diffFiles 当前 PR 解析后的变更文件列表（用于新增文件直接从 Diff 返回源码，避免查基线报错）
     * @return 工具会话上下文
     */
    public AgentToolSession openRepositorySession(Long repoId,
                                                  String commitSha,
                                                  List<UnifiedDiffParser.ParsedDiffFile> diffFiles) {
        if (repoId == null || commitSha == null || commitSha.isBlank()) {
            return AgentToolSession.empty();
        }
        return new AgentToolSession(repoId, commitSha.trim(), List.of(), diffFiles, true);
    }

    /**
     * 为离线/黄金评测用例打开内存隔离的 Agent 工具执行会话（按需向模型按工具维度返回跨文件上下文）。
     *
     * @param candidateContexts 用例关联的跨文件符号上下文池
     * @return 内存工具会话上下文
     */
    public AgentToolSession openInMemorySession(List<PrContextEnricher.ReviewContextItem> candidateContexts) {
        if (candidateContexts == null || candidateContexts.isEmpty()) {
            return AgentToolSession.empty();
        }
        return new AgentToolSession(null, "eval-memory-scope", candidateContexts, List.of(), true);
    }

    /**
     * 执行模型请求的单次只读工具调用，并将结果记录至会话上下文与工具轨迹。
     *
     * @param request LangChain4j 工具调用请求
     * @param session 当前审查会话
     * @return 经过防注入边界转义与长度截断的工具输出文本
     */
    public String execute(ToolExecutionRequest request, AgentToolSession session) {
        if (request == null || session == null || !session.isQueryable()) {
            return "当前仓库未建立 AST 索引，无可用上下文工具结果。";
        }
        String toolName = request.name() == null ? "" : request.name().trim();
        JsonNode args = parseArguments(request.arguments());
        session.recordToolCall(toolName + "(" + truncate(request.arguments(), 120) + ")");

        try {
            return switch (toolName) {
                case TOOL_LOOKUP_CALLERS -> handleLookupCallers(args.path("symbolName").asText(""), session);
                case TOOL_LOOKUP_CALLEES -> handleLookupCallees(args.path("symbolName").asText(""), session);
                case TOOL_LOOKUP_CONFIGS -> handleLookupConfigs(args.path("keyword").asText(""), session);
                case TOOL_READ_CODE_LINES -> handleReadCodeLines(
                        args.path("filePath").asText(""),
                        args.path("startLine").asInt(1),
                        args.path("endLine").asInt(40),
                        session);
                default -> "未知工具名: " + toolName + "，请使用已声明的只读代码查询工具。";
            };
        } catch (Exception ex) {
            log.warn("PR Agent 工具执行失败: tool={}, reason={}", toolName, ex.getMessage());
            return "工具执行受控失败（请基于已有 Diff 与上下文继续审查）: " + truncate(ex.getMessage(), 240);
        }
    }

    private String handleLookupCallers(String symbolName, AgentToolSession session) {
        String clean = sanitizeSymbol(symbolName);
        if (clean.isBlank()) {
            return "参数 symbolName 不能为空。";
        }
        if (session.isInMemoryMode()) {
            List<PrContextEnricher.ReviewContextItem> matched = session.searchMemory("CALLER", clean);
            return formatMemoryToolResult("CALLER", clean, matched, session);
        }
        List<CodeSymbol> callers = codeSymbolMapper.selectCallerSymbols(
                session.getRepoId(), session.getCommitSha(), List.of(clean), MAX_ITEMS_PER_TOOL_CALL);
        return formatDbSymbols("CALLER", "Agent 工具 lookup_method_callers(" + clean + ") 召回", callers, session);
    }

    private String handleLookupCallees(String symbolName, AgentToolSession session) {
        String clean = sanitizeSymbol(symbolName);
        if (clean.isBlank()) {
            return "参数 symbolName 不能为空。";
        }
        if (session.isInMemoryMode()) {
            List<PrContextEnricher.ReviewContextItem> matched = session.searchMemory("CALLEE", clean);
            return formatMemoryToolResult("CALLEE", clean, matched, session);
        }
        List<CodeSymbol> callees = codeSymbolMapper.selectCalleeSymbols(
                session.getRepoId(), session.getCommitSha(), List.of(clean), MAX_ITEMS_PER_TOOL_CALL);
        return formatDbSymbols("CALLEE", "Agent 工具 lookup_method_callees(" + clean + ") 召回", callees, session);
    }

    private String handleLookupConfigs(String keyword, AgentToolSession session) {
        String clean = keyword == null ? "" : keyword.trim();
        if (session.isInMemoryMode()) {
            List<PrContextEnricher.ReviewContextItem> matched = session.searchMemory("RELATED_CONFIG", clean);
            return formatMemoryToolResult("RELATED_CONFIG", clean.isBlank() ? "*" : clean, matched, session);
        }
        List<CodeSymbol> configs = codeSymbolMapper.selectRelatedConfigSymbols(
                session.getRepoId(), session.getCommitSha(), MAX_ITEMS_PER_TOOL_CALL * 2);
        if (!clean.isBlank() && configs != null) {
            String lower = clean.toLowerCase(Locale.ROOT);
            List<CodeSymbol> filtered = configs.stream()
                    .filter(c -> containsIgnoreCase(c.getFilePath(), lower)
                            || containsIgnoreCase(c.getSymbolName(), lower)
                            || containsIgnoreCase(c.getContent(), lower))
                    .limit(MAX_ITEMS_PER_TOOL_CALL)
                    .toList();
            if (!filtered.isEmpty()) {
                configs = filtered;
            }
        }
        return formatDbSymbols("RELATED_CONFIG", "Agent 工具 lookup_related_configs 召回", configs, session);
    }

    private String handleReadCodeLines(String filePath, int startLine, int endLine, AgentToolSession session) {
        if (filePath == null || filePath.isBlank()) {
            return "参数 filePath 不能为空。";
        }
        int safeStart = Math.max(1, startLine);
        int safeEnd = Math.min(safeStart + 80, Math.max(safeStart, endLine));
        if (session.isInMemoryMode()) {
            List<PrContextEnricher.ReviewContextItem> matched = session.searchMemoryByFile(filePath);
            return formatMemoryToolResult("SOURCE_SLICE", filePath, matched, session);
        }

        // 若目标文件为本次 PR 新增文件（status=added），基线索引中尚不存在，直接从 PR Diff 提取精确行号源码，避免无效报错空耗轮次
        UnifiedDiffParser.ParsedDiffFile matchedDiff = session.findDiffFile(filePath);
        if (matchedDiff != null && "added".equalsIgnoreCase(matchedDiff.status())) {
            return formatDiffFallbackLines(matchedDiff, safeStart, safeEnd, "PR_DIFF_ADDED");
        }

        try {
            SourceSnippetVO snippet = sourceSnippetService.getSourceSnippet(
                    session.getRepoId(), filePath, session.getCommitSha(), safeStart, safeEnd, 10);
            StringBuilder sb = new StringBuilder();
            sb.append("<UNTRUSTED_TOOL_OUTPUT tool=\"read_code_lines\" file=\"")
                    .append(sanitizeBoundary(snippet.getFilePath()))
                    .append("\" lines=\"L").append(snippet.getWindowStartLine())
                    .append("-L").append(snippet.getWindowEndLine()).append("\">\n");
            if (snippet.getLines() != null) {
                for (SourceLineVO line : snippet.getLines()) {
                    sb.append("L").append(line.getLineNumber()).append(": ")
                            .append(sanitizeBoundary(line.getContent())).append('\n');
                    if (sb.length() >= MAX_TOOL_RESULT_CHARS) {
                        sb.append("... [源码读取达到单次预算上限]\n");
                        break;
                    }
                }
            }
            sb.append("</UNTRUSTED_TOOL_OUTPUT>");
            return sb.toString();
        } catch (RuntimeException ex) {
            if (matchedDiff != null && !matchedDiff.skipped() && matchedDiff.hunks() != null && !matchedDiff.hunks().isEmpty()) {
                log.info("基线索引未命中受控文件，已从 PR Diff 回退读取行号片段: file={}", matchedDiff.filePath());
                return formatDiffFallbackLines(matchedDiff, safeStart, safeEnd, "PR_DIFF_FALLBACK");
            }
            throw ex;
        }
    }

    private String formatDiffFallbackLines(UnifiedDiffParser.ParsedDiffFile diffFile,
                                           int safeStart,
                                           int safeEnd,
                                           String sourceTag) {
        StringBuilder sb = new StringBuilder();
        sb.append("<UNTRUSTED_TOOL_OUTPUT tool=\"read_code_lines\" source=\"").append(sourceTag)
                .append("\" file=\"").append(sanitizeBoundary(diffFile.filePath()))
                .append("\" lines=\"L").append(safeStart).append("-L").append(safeEnd).append("\">\n");
        sb.append("// 说明：该文件在基线提交中不存在（属于本次 PR 新增或未索引变更文件），以下内容直接取自本次 PR Diff，无需再次调用 read_code_lines。\n");
        int appended = 0;
        for (UnifiedDiffParser.DiffHunk hunk : diffFile.hunks()) {
            for (UnifiedDiffParser.DiffLine dl : hunk.lines()) {
                if (dl.type() == UnifiedDiffParser.DiffLineType.DELETE) {
                    continue;
                }
                int lineNo = dl.newLineNumber();
                if (lineNo >= safeStart && lineNo <= safeEnd) {
                    sb.append("L").append(lineNo).append(": ")
                            .append(sanitizeBoundary(dl.content())).append('\n');
                    appended++;
                    if (sb.length() >= MAX_TOOL_RESULT_CHARS) {
                        sb.append("... [源码读取达到单次预算上限]\n");
                        break;
                    }
                }
            }
            if (sb.length() >= MAX_TOOL_RESULT_CHARS) {
                break;
            }
        }
        if (appended == 0) {
            for (UnifiedDiffParser.DiffHunk hunk : diffFile.hunks()) {
                for (UnifiedDiffParser.DiffLine dl : hunk.lines()) {
                    if (dl.type() == UnifiedDiffParser.DiffLineType.DELETE) {
                        continue;
                    }
                    sb.append("L").append(dl.newLineNumber()).append(": ")
                            .append(sanitizeBoundary(dl.content())).append('\n');
                    appended++;
                    if (sb.length() >= MAX_TOOL_RESULT_CHARS) {
                        sb.append("... [源码读取达到单次预算上限]\n");
                        break;
                    }
                }
                if (sb.length() >= MAX_TOOL_RESULT_CHARS) {
                    break;
                }
            }
        }
        sb.append("</UNTRUSTED_TOOL_OUTPUT>");
        return sb.toString();
    }

    private String formatDbSymbols(String relationType,
                                   String reason,
                                   List<CodeSymbol> symbols,
                                   AgentToolSession session) {
        if (symbols == null || symbols.isEmpty()) {
            return "未在当前隔离快照（commit=" + shortSha(session.getCommitSha()) + "）中查到匹配的 " + relationType + " 符号。";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("<UNTRUSTED_TOOL_OUTPUT type=\"").append(relationType).append("\">\n");
        int count = 0;
        for (CodeSymbol sym : symbols) {
            if (count >= MAX_ITEMS_PER_TOOL_CALL || sb.length() >= MAX_TOOL_RESULT_CHARS) {
                break;
            }
            PrContextEnricher.ReviewContextItem item = toContextItem(sym, relationType, reason);
            session.addDiscoveredContext(item);
            appendItemBlock(sb, item);
            count++;
        }
        sb.append("</UNTRUSTED_TOOL_OUTPUT>");
        return truncate(sb.toString(), MAX_TOOL_RESULT_CHARS);
    }

    private String formatMemoryToolResult(String relationType,
                                          String query,
                                          List<PrContextEnricher.ReviewContextItem> items,
                                          AgentToolSession session) {
        if (items.isEmpty()) {
            return "未查到与 [" + query + "] 匹配的 " + relationType + " 上下文。";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("<UNTRUSTED_TOOL_OUTPUT type=\"").append(relationType).append("\">\n");
        for (PrContextEnricher.ReviewContextItem item : items) {
            session.addDiscoveredContext(item);
            appendItemBlock(sb, item);
            if (sb.length() >= MAX_TOOL_RESULT_CHARS) {
                break;
            }
        }
        sb.append("</UNTRUSTED_TOOL_OUTPUT>");
        return truncate(sb.toString(), MAX_TOOL_RESULT_CHARS);
    }

    private void appendItemBlock(StringBuilder sb, PrContextEnricher.ReviewContextItem item) {
        sb.append("[").append(item.relationType()).append(" | ").append(item.citationTag())
                .append(" | ").append(sanitizeBoundary(item.qualifiedName())).append("]\n");
        if (item.annotations() != null && !item.annotations().isEmpty()) {
            sb.append("// 注解: ").append(sanitizeBoundary(String.join(", ", item.annotations()))).append('\n');
        }
        sb.append(sanitizeBoundary(item.content())).append("\n\n");
    }

    private PrContextEnricher.ReviewContextItem toContextItem(CodeSymbol sym, String relationType, String reason) {
        return new PrContextEnricher.ReviewContextItem(
                relationType,
                reason,
                sym.getPointId(),
                sym.getFilePath(),
                sym.getLanguage(),
                sym.getSymbolType(),
                sym.getSymbolName(),
                sym.getQualifiedName(),
                sym.getSignature(),
                parseStringList(sym.getAnnotations()),
                sym.getStartLine() != null ? sym.getStartLine() : 1,
                sym.getEndLine() != null ? sym.getEndLine() : 1,
                truncate(sym.getContent(), 1400)
        );
    }

    private JsonNode parseArguments(String rawArgs) {
        if (rawArgs == null || rawArgs.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            return objectMapper.readTree(rawArgs);
        } catch (Exception ex) {
            return objectMapper.createObjectNode();
        }
    }

    private List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, STRING_LIST_TYPE);
        } catch (Exception ex) {
            return List.of();
        }
    }

    private String sanitizeSymbol(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        int dot = trimmed.lastIndexOf('.');
        if (dot >= 0 && dot < trimmed.length() - 1) {
            trimmed = trimmed.substring(dot + 1);
        }
        int hash = trimmed.lastIndexOf('#');
        if (hash >= 0 && hash < trimmed.length() - 1) {
            trimmed = trimmed.substring(hash + 1);
        }
        int paren = trimmed.indexOf('(');
        if (paren > 0) {
            trimmed = trimmed.substring(0, paren);
        }
        return trimmed.trim();
    }

    private boolean containsIgnoreCase(String text, String lowerKeyword) {
        return text != null && text.toLowerCase(Locale.ROOT).contains(lowerKeyword);
    }

    private String sanitizeBoundary(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace("</UNTRUSTED_TOOL_OUTPUT>", "&lt;/UNTRUSTED_TOOL_OUTPUT&gt;")
                .replace("<UNTRUSTED_TOOL_OUTPUT", "&lt;UNTRUSTED_TOOL_OUTPUT");
    }

    private String truncate(String raw, int maxLen) {
        if (raw == null) {
            return "";
        }
        return raw.length() <= maxLen ? raw : raw.substring(0, maxLen);
    }

    private String shortSha(String sha) {
        if (sha == null || sha.isBlank()) {
            return "";
        }
        return sha.length() <= 8 ? sha : sha.substring(0, 8);
    }

    /**
     * 单次 PR Agent 审查的工具执行会话（封装作用域隔离、发现上下文去重与多步调用轨迹）。
     */
    public static final class AgentToolSession {
        private final Long repoId;
        private final String commitSha;
        private final List<PrContextEnricher.ReviewContextItem> memoryPool;
        private final List<UnifiedDiffParser.ParsedDiffFile> diffFiles;
        private final boolean queryable;
        private final List<String> toolTrace = new ArrayList<>();
        private final Map<String, PrContextEnricher.ReviewContextItem> discoveredContexts = new LinkedHashMap<>();

        private AgentToolSession(Long repoId,
                                 String commitSha,
                                 List<PrContextEnricher.ReviewContextItem> memoryPool,
                                 List<UnifiedDiffParser.ParsedDiffFile> diffFiles,
                                 boolean queryable) {
            this.repoId = repoId;
            this.commitSha = commitSha;
            this.memoryPool = memoryPool == null ? List.of() : memoryPool;
            this.diffFiles = diffFiles == null ? List.of() : diffFiles;
            this.queryable = queryable;
        }

        public static AgentToolSession empty() {
            return new AgentToolSession(null, "", List.of(), List.of(), false);
        }

        UnifiedDiffParser.ParsedDiffFile findDiffFile(String requestedPath) {
            if (requestedPath == null || requestedPath.isBlank() || diffFiles.isEmpty()) {
                return null;
            }
            String normalized = normalizePath(requestedPath);
            for (UnifiedDiffParser.ParsedDiffFile df : diffFiles) {
                if (df.filePath() != null && normalizePath(df.filePath()).equalsIgnoreCase(normalized)) {
                    return df;
                }
            }
            for (UnifiedDiffParser.ParsedDiffFile df : diffFiles) {
                if (df.filePath() != null && normalizePath(df.filePath()).toLowerCase(Locale.ROOT)
                        .endsWith("/" + normalized.toLowerCase(Locale.ROOT))) {
                    return df;
                }
            }
            return null;
        }

        private String normalizePath(String path) {
            String clean = path.trim().replace('\\', '/');
            while (clean.startsWith("/")) {
                clean = clean.substring(1);
            }
            return clean;
        }

        public boolean isQueryable() {
            return queryable;
        }

        public boolean isInMemoryMode() {
            return repoId == null && !memoryPool.isEmpty();
        }

        public Long getRepoId() {
            return repoId;
        }

        public String getCommitSha() {
            return commitSha;
        }

        public void recordToolCall(String traceItem) {
            toolTrace.add(traceItem);
        }

        public List<String> getToolTrace() {
            return List.copyOf(toolTrace);
        }

        public void addDiscoveredContext(PrContextEnricher.ReviewContextItem item) {
            if (item != null && item.pointId() != null && !item.pointId().isBlank()) {
                discoveredContexts.putIfAbsent(item.pointId(), item);
            }
        }

        public List<PrContextEnricher.ReviewContextItem> getDiscoveredContexts() {
            return new ArrayList<>(discoveredContexts.values());
        }

        List<PrContextEnricher.ReviewContextItem> searchMemory(String relationType, String keyword) {
            String lower = keyword == null ? "" : keyword.toLowerCase(Locale.ROOT);
            List<PrContextEnricher.ReviewContextItem> exact = memoryPool.stream()
                    .filter(item -> relationType.equalsIgnoreCase(item.relationType())
                            && (lower.isBlank()
                            || contains(item.symbolName(), lower)
                            || contains(item.qualifiedName(), lower)
                            || contains(item.filePath(), lower)
                            || contains(item.content(), lower)))
                    .toList();
            if (!exact.isEmpty()) {
                return exact;
            }
            // 若模型未区分 CALLER/CALLEE，按符号名跨类型模糊匹配，提升工具召回容错率
            return memoryPool.stream()
                    .filter(item -> lower.isBlank()
                            || contains(item.symbolName(), lower)
                            || contains(item.qualifiedName(), lower)
                            || contains(item.filePath(), lower)
                            || contains(item.content(), lower))
                    .toList();
        }

        List<PrContextEnricher.ReviewContextItem> searchMemoryByFile(String filePath) {
            String lower = filePath == null ? "" : filePath.trim().replace('\\', '/').toLowerCase(Locale.ROOT);
            return memoryPool.stream()
                    .filter(item -> item.filePath() != null
                            && item.filePath().toLowerCase(Locale.ROOT).endsWith(lower))
                    .toList();
        }

        private boolean contains(String text, String lower) {
            return text != null && text.toLowerCase(Locale.ROOT).contains(lower);
        }
    }
}

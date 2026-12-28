package com.codepulse.service.review;

import com.codepulse.entity.CodeSymbol;
import com.codepulse.entity.RepoProject;
import com.codepulse.mapper.CodeSymbolMapper;
import com.codepulse.service.vector.EmbeddingService;
import com.codepulse.service.vector.QdrantSearchHit;
import com.codepulse.service.vector.QdrantVectorService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * PR 审查上下文增强召回引擎。
 * <p>
 * 基于已索引仓库的 {@code cp_code_symbol} AST 符号表与 Qdrant 向量库（强制 {@code repoId + commitSha} 物理隔离），
 * 自动为 PR 变更文件补齐四类关键上下文：
 * <ol>
 *     <li>{@code CHANGED_SYMBOL}：变更行所落入的完整 AST 方法与类定义；</li>
 *     <li>{@code CALLER}：通过 {@code called_symbols} 反向查出的上游调用方；</li>
 *     <li>{@code CALLEE}：变更方法体内及新增 Diff 行所调用的下游被调用方定义；</li>
 *     <li>{@code RELATED_CONFIG} / {@code SEMANTIC_RELATED}：关联配置切片及 Qdrant 语义强相关代码约束。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PrContextEnricher {

    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {
    };
    private static final int MAX_CHANGED_SYMBOLS = 8;
    private static final int MAX_CALLERS = 6;
    private static final int MAX_CALLEES = 6;
    private static final int MAX_CONFIGS = 4;
    private static final int MAX_SEMANTIC_HITS = 5;
    private static final int MAX_TOTAL_CONTEXT_ITEMS = 18;
    private static final int MAX_CONTEXT_CODE_CHARS = 1600;

    private static final Set<String> NOISY_METHOD_NAMES = Set.of(
            "main", "toString", "equals", "hashCode", "get", "set", "of", "from", "build", "builder",
            "add", "put", "remove", "size", "isEmpty", "stream", "map", "filter", "toList", "valueOf",
            "info", "warn", "error", "debug", "format", "trim", "length", "contains", "startsWith", "endsWith"
    );

    private final CodeSymbolMapper codeSymbolMapper;
    private final EmbeddingService embeddingService;
    private final QdrantVectorService qdrantVectorService;
    private final ObjectMapper objectMapper;

    /**
     * 为目标 PR 召回调用方、被调用方、关联配置与语义关联上下文（默认使用仓库当前生效 Commit）。
     *
     * @param prData     GitHub PR 元信息
     * @param diffFiles  解析后的变更文件列表
     * @param linkedRepo 已关联的已索引仓库元数据（可为 {@code null}，为空时优雅降级为 {@code DIFF_ONLY} 模式）
     * @return 上下文增强汇总结果
     */
    public EnrichedPrContext enrich(GitHubPrClient.GitHubPrData prData,
                                    List<UnifiedDiffParser.ParsedDiffFile> diffFiles,
                                    RepoProject linkedRepo) {
        String defaultCommit = (linkedRepo != null && linkedRepo.getActiveCommitSha() != null)
                ? linkedRepo.getActiveCommitSha().trim()
                : "";
        return enrich(prData, diffFiles, linkedRepo, defaultCommit);
    }

    /**
     * 按显式指定的 {@code targetCommitSha} 为目标 PR 召回隔离上下文（支持当前仓库生效版本较新、PR 基线较旧的多版本共存场景）。
     *
     * @param prData          GitHub PR 元信息
     * @param diffFiles       解析后的变更文件列表
     * @param linkedRepo      已关联的仓库元数据（可为 {@code null}）
     * @param targetCommitSha 明确用于检索的已索引 Commit SHA（为空时回退至仓库 {@code activeCommitSha}）
     * @return 上下文增强汇总结果
     */
    public EnrichedPrContext enrich(GitHubPrClient.GitHubPrData prData,
                                    List<UnifiedDiffParser.ParsedDiffFile> diffFiles,
                                    RepoProject linkedRepo,
                                    String targetCommitSha) {
        String effectiveCommit = (targetCommitSha != null && !targetCommitSha.isBlank())
                ? targetCommitSha.trim()
                : (linkedRepo != null && linkedRepo.getActiveCommitSha() != null
                ? linkedRepo.getActiveCommitSha().trim()
                : "");
        if (linkedRepo == null
                || linkedRepo.getId() == null
                || effectiveCommit.isBlank()) {
            return new EnrichedPrContext("DIFF_ONLY", null, "", List.of());
        }

        Long repoId = linkedRepo.getId();
        String commitSha = effectiveCommit;
        Map<String, ReviewContextItem> collected = new LinkedHashMap<>();

        Set<String> changedMethodNames = new LinkedHashSet<>();
        Set<String> calleeCandidateNames = new LinkedHashSet<>();
        List<String> semanticQueryParts = new ArrayList<>();
        if (prData.title() != null && !prData.title().isBlank()) {
            semanticQueryParts.add(prData.title().trim());
        }

        // 1. 召回与变更行区间重叠的 AST 符号定义（CHANGED_SYMBOL）
        int changedCount = 0;
        for (UnifiedDiffParser.ParsedDiffFile file : diffFiles) {
            if (file.skipped()) {
                continue;
            }
            semanticQueryParts.add(file.filePath());
            for (String addedRef : file.addedReferencedSymbols()) {
                String clean = extractLeafSymbolName(addedRef);
                if (isMeaningfulSymbol(clean)) {
                    calleeCandidateNames.add(clean);
                }
            }

            String lookupPath = (file.previousFilePath() != null && !file.previousFilePath().isBlank())
                    ? file.previousFilePath()
                    : file.filePath();
            List<CodeSymbol> overlapping = codeSymbolMapper.selectOverlappingSymbols(
                    repoId, commitSha, lookupPath, file.minChangedLine(), file.maxChangedLine());
            if (overlapping == null) {
                continue;
            }
            for (CodeSymbol sym : overlapping) {
                if (changedCount < MAX_CHANGED_SYMBOLS) {
                    boolean added = putContextItem(collected, sym, "CHANGED_SYMBOL",
                            "与 PR 变更行 L" + file.minChangedLine() + "-L" + file.maxChangedLine() + " 重叠的 AST 符号");
                    if (added) {
                        changedCount++;
                    }
                }
                if (isMeaningfulSymbol(sym.getSymbolName())) {
                    changedMethodNames.add(sym.getSymbolName());
                }
                for (String call : parseJsonList(sym.getCalledSymbols())) {
                    String leaf = extractLeafSymbolName(call);
                    if (isMeaningfulSymbol(leaf)) {
                        calleeCandidateNames.add(leaf);
                    }
                }
            }
        }

        // 2. 反向召回调用方（CALLER）：谁调用了本次 PR 改动的方法？
        if (!changedMethodNames.isEmpty()) {
            List<String> targetCallTerms = limitList(changedMethodNames, 10);
            List<CodeSymbol> callers = codeSymbolMapper.selectCallerSymbols(
                    repoId, commitSha, targetCallTerms, MAX_CALLERS * 2);
            int callerCount = 0;
            if (callers != null) {
                for (CodeSymbol caller : callers) {
                    if (callerCount >= MAX_CALLERS || collected.size() >= MAX_TOTAL_CONTEXT_ITEMS) {
                        break;
                    }
                    if (putContextItem(collected, caller, "CALLER", "上游调用方（called_symbols 引用了本次变更符号）")) {
                        callerCount++;
                    }
                }
            }
        }

        // 3. 正向召回被调用方（CALLEE）：本次改动的方法体内调用了哪些关键下游实现？
        calleeCandidateNames.removeAll(changedMethodNames);
        if (!calleeCandidateNames.isEmpty() && collected.size() < MAX_TOTAL_CONTEXT_ITEMS) {
            List<String> calleeTerms = limitList(calleeCandidateNames, 12);
            List<CodeSymbol> callees = codeSymbolMapper.selectCalleeSymbols(
                    repoId, commitSha, calleeTerms, MAX_CALLEES * 2);
            int calleeCount = 0;
            if (callees != null) {
                for (CodeSymbol callee : callees) {
                    if (calleeCount >= MAX_CALLEES || collected.size() >= MAX_TOTAL_CONTEXT_ITEMS) {
                        break;
                    }
                    if (putContextItem(collected, callee, "CALLEE", "被调用方定义（供核查事务传播、锁机制与慢速 IO）")) {
                        calleeCount++;
                    }
                }
            }
        }

        // 4. 召回关联配置与基础设施切片（RELATED_CONFIG）
        if (collected.size() < MAX_TOTAL_CONTEXT_ITEMS) {
            List<CodeSymbol> configs = codeSymbolMapper.selectRelatedConfigSymbols(repoId, commitSha, MAX_CONFIGS * 2);
            int configCount = 0;
            if (configs != null) {
                for (CodeSymbol cfg : configs) {
                    if (configCount >= MAX_CONFIGS || collected.size() >= MAX_TOTAL_CONTEXT_ITEMS) {
                        break;
                    }
                    if (putContextItem(collected, cfg, "RELATED_CONFIG", "仓库关联配置/拦截器/建表约束")) {
                        configCount++;
                    }
                }
            }
        }

        // 5. Qdrant 语义补充召回（严格携带 repoId + commitSha 隔离；若未配 Key 或网络异常则优雅降级）
        if (collected.size() < MAX_TOTAL_CONTEXT_ITEMS && !semanticQueryParts.isEmpty()) {
            String semanticQuery = String.join(" ", semanticQueryParts);
            if (semanticQuery.length() > 600) {
                semanticQuery = semanticQuery.substring(0, 600);
            }
            enrichWithQdrantSemantics(repoId, commitSha, semanticQuery, collected);
        }

        List<ReviewContextItem> items = new ArrayList<>(collected.values());
        log.info("PR 上下文增强召回完成: repoId={}, commit={}, items={}", repoId, shortSha(commitSha), items.size());
        return new EnrichedPrContext("CONTEXT_ENHANCED", repoId, commitSha, items);
    }

    private void enrichWithQdrantSemantics(Long repoId,
                                           String commitSha,
                                           String semanticQuery,
                                           Map<String, ReviewContextItem> collected) {
        try {
            float[] queryVector = embeddingService.embedQuery(semanticQuery);
            List<QdrantSearchHit> hits = qdrantVectorService.searchScoped(repoId, commitSha, queryVector, MAX_SEMANTIC_HITS, null);
            for (QdrantSearchHit hit : hits) {
                if (collected.size() >= MAX_TOTAL_CONTEXT_ITEMS) {
                    break;
                }
                if (hit.pointId() == null || collected.containsKey(hit.pointId())) {
                    continue;
                }
                collected.put(hit.pointId(), new ReviewContextItem(
                        "SEMANTIC_RELATED",
                        "Qdrant 语义强相关代码上下文 (score=" + Math.round(hit.score() * 1000.0d) / 1000.0d + ")",
                        hit.pointId(),
                        hit.filePath(),
                        hit.language(),
                        hit.symbolType(),
                        hit.symbolName(),
                        hit.qualifiedName(),
                        hit.signature(),
                        hit.annotations(),
                        hit.startLine(),
                        hit.endLine(),
                        truncateCode(hit.content())
                ));
            }
        } catch (Exception ex) {
            log.warn("PR 上下文增强 Qdrant 语义补充降级跳过（保留 AST 符号上下文）: repoId={}, reason={}",
                    repoId, ex.getMessage());
        }
    }

    private boolean putContextItem(Map<String, ReviewContextItem> collected,
                                   CodeSymbol sym,
                                   String relationType,
                                   String reason) {
        if (sym == null || sym.getPointId() == null || sym.getPointId().isBlank()) {
            return false;
        }
        if (collected.containsKey(sym.getPointId())) {
            return false;
        }
        collected.put(sym.getPointId(), new ReviewContextItem(
                relationType,
                reason,
                sym.getPointId(),
                sym.getFilePath(),
                sym.getLanguage(),
                sym.getSymbolType(),
                sym.getSymbolName(),
                sym.getQualifiedName(),
                sym.getSignature(),
                parseJsonList(sym.getAnnotations()),
                sym.getStartLine() != null ? sym.getStartLine() : 1,
                sym.getEndLine() != null ? sym.getEndLine() : 1,
                truncateCode(sym.getContent())
        ));
        return true;
    }

    private String extractLeafSymbolName(String rawCall) {
        if (rawCall == null || rawCall.isBlank()) {
            return "";
        }
        String trimmed = rawCall.trim();
        if (trimmed.startsWith("@")) {
            return "";
        }
        int dot = trimmed.lastIndexOf('.');
        String leaf = dot >= 0 ? trimmed.substring(dot + 1) : trimmed;
        int hash = leaf.lastIndexOf('#');
        if (hash >= 0) {
            leaf = leaf.substring(hash + 1);
        }
        int paren = leaf.indexOf('(');
        if (paren >= 0) {
            leaf = leaf.substring(0, paren);
        }
        return leaf.trim();
    }

    private boolean isMeaningfulSymbol(String name) {
        if (name == null || name.length() < 3) {
            return false;
        }
        return !NOISY_METHOD_NAMES.contains(name) && !NOISY_METHOD_NAMES.contains(name.toLowerCase(Locale.ROOT));
    }

    private List<String> parseJsonList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, STRING_LIST_TYPE);
        } catch (Exception ex) {
            return List.of();
        }
    }

    private List<String> limitList(Set<String> set, int max) {
        List<String> out = new ArrayList<>(Math.min(max, set.size()));
        for (String item : set) {
            if (out.size() >= max) {
                break;
            }
            out.add(item);
        }
        return out;
    }

    private String truncateCode(String content) {
        if (content == null) {
            return "";
        }
        return content.length() <= MAX_CONTEXT_CODE_CHARS
                ? content
                : content.substring(0, MAX_CONTEXT_CODE_CHARS) + "\n// ... [上下文已截断]";
    }

    private String shortSha(String sha) {
        return sha.length() <= 8 ? sha : sha.substring(0, 8);
    }

    /**
     * 单条 PR 增强上下文条目。
     */
    public record ReviewContextItem(
            String relationType,
            String reason,
            String pointId,
            String filePath,
            String language,
            String symbolType,
            String symbolName,
            String qualifiedName,
            String signature,
            List<String> annotations,
            int startLine,
            int endLine,
            String content
    ) {
        public String citationTag() {
            return "[" + filePath + ":L" + startLine + "-L" + endLine + "]";
        }
    }

    /**
     * PR 上下文增强召回结果汇总。
     */
    public record EnrichedPrContext(
            String contextMode,
            Long repoId,
            String indexedCommitSha,
            List<ReviewContextItem> items
    ) {
    }
}

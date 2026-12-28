package com.codepulse.service.qa;

import com.codepulse.service.retrieval.RetrievedCodeCandidate;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 精确行号引用白名单校验器（防 LLM 编造文件路径或虚假行号幻觉）。
 * <p>
 * 强制校验大模型回答中形如 {@code [File.java:L10-L45]} 或 {@code [src/main/java/Foo.java:L10-L45]} 的引用标记：
 * <ul>
 *     <li>仅允许命中本次送入上下文的召回证据白名单，且引用行号区间必须完全落入对应证据的 {@code [startLine, endLine]} 内；</li>
 *     <li>合法的短文件名引用在无重名歧义时自动规范化为唯一 POSIX 相对路径标记，便于前端精准跳转；</li>
 *     <li>任何未在白名单中出现或行号越界的引用一律拦截剥离并记入审计清单；</li>
 *     <li>若模型漏写合法引用，自动基于高分白名单证据追加「已验证参考代码依据」兜底区块。</li>
 * </ul>
 */
@Slf4j
@Component
public class CitationValidator {

    /**
     * 匹配 {@code [path/File.java:L10-L45]} 或 {@code [File.java:L10]} 形式的代码行号引用标签。
     */
    private static final Pattern CITATION_PATTERN = Pattern.compile(
            "\\[([A-Za-z0-9_./-]+):L(\\d+)(?:-L?(\\d+))?\\]"
    );

    /**
     * 对大模型生成的原始回答执行精确行号引用白名单校验、规范化重写与幻觉引用剥离。
     *
     * @param rawAnswer       大模型生成的原始文本
     * @param evidences       本次送入大模型上下文的白名单证据列表
     * @param minRerankScore  有效参考证据的最低 Rerank 阈值
     * @return 校验净化后的文本、已验证引用清单与被拦截的非法引用清单
     */
    public ValidationResult validateAndSanitize(String rawAnswer,
                                                List<RetrievedCodeCandidate> evidences,
                                                double minRerankScore) {
        String sourceText = rawAnswer == null ? "" : rawAnswer.trim();
        List<RetrievedCodeCandidate> safeEvidences = evidences == null ? List.of() : evidences;

        Map<String, VerifiedCitation> verifiedMap = new LinkedHashMap<>();
        List<String> strippedCitations = new ArrayList<>();

        Matcher matcher = CITATION_PATTERN.matcher(sourceText);
        StringBuffer rewritten = new StringBuffer();

        while (matcher.find()) {
            String fullMatch = matcher.group(0);
            String rawPath = matcher.group(1);
            int startLine = parsePositiveInt(matcher.group(2));
            int endLine = matcher.group(3) != null ? parsePositiveInt(matcher.group(3)) : startLine;

            RetrievedCodeCandidate matched = matchWhitelistEvidence(rawPath, startLine, endLine, safeEvidences);
            if (matched != null) {
                String canonicalTag = "[" + matched.getFilePath() + ":L" + startLine + "-L" + endLine + "]";
                String dedupKey = matched.getFilePath() + ":" + startLine + "-" + endLine;
                verifiedMap.putIfAbsent(dedupKey, new VerifiedCitation(
                        canonicalTag,
                        matched.getFilePath(),
                        matched.extractFileName(),
                        startLine,
                        endLine,
                        matched.getSymbolName(),
                        matched.getSymbolType(),
                        matched.getPointId(),
                        matched.getRerankScore()
                ));
                matcher.appendReplacement(rewritten, Matcher.quoteReplacement(canonicalTag));
            } else {
                strippedCitations.add(fullMatch);
                log.warn("白名单拦截未验证或越界代码引用: citation={}", fullMatch);
                matcher.appendReplacement(rewritten, "");
            }
        }
        matcher.appendTail(rewritten);

        String sanitized = cleanExtraSpaces(rewritten.toString());
        boolean fallbackAppended = false;

        // 若模型未输出任何通过校验的行号引用，基于本次高分白名单证据补充可跳转溯源依据
        if (verifiedMap.isEmpty() && !safeEvidences.isEmpty()) {
            List<RetrievedCodeCandidate> fallbackCandidates = safeEvidences.stream()
                    .filter(e -> e.getRerankScore() == null || e.getRerankScore() >= minRerankScore)
                    .limit(3)
                    .toList();
            if (fallbackCandidates.isEmpty()) {
                fallbackCandidates = safeEvidences.stream().limit(2).toList();
            }
            StringBuilder appendix = new StringBuilder();
            appendix.append("\n\n**已验证参考代码依据**：\n");
            for (RetrievedCodeCandidate c : fallbackCandidates) {
                String tag = c.buildCitationTag();
                String dedupKey = c.getFilePath() + ":" + c.getStartLine() + "-" + c.getEndLine();
                verifiedMap.putIfAbsent(dedupKey, new VerifiedCitation(
                        tag,
                        c.getFilePath(),
                        c.extractFileName(),
                        c.getStartLine(),
                        c.getEndLine(),
                        c.getSymbolName(),
                        c.getSymbolType(),
                        c.getPointId(),
                        c.getRerankScore()
                ));
                appendix.append("- ").append(tag);
                if (c.getQualifiedName() != null && !c.getQualifiedName().isBlank()) {
                    appendix.append("（").append(c.getQualifiedName()).append("）");
                }
                appendix.append('\n');
            }
            sanitized = sanitized + appendix.toString().stripTrailing();
            fallbackAppended = true;
        }

        return new ValidationResult(
                sanitized,
                new ArrayList<>(verifiedMap.values()),
                strippedCitations,
                fallbackAppended
        );
    }

    private RetrievedCodeCandidate matchWhitelistEvidence(String rawPath,
                                                          int citedStart,
                                                          int citedEnd,
                                                          List<RetrievedCodeCandidate> evidences) {
        if (rawPath == null || rawPath.isBlank() || citedStart <= 0 || citedEnd < citedStart) {
            return null;
        }
        // 拒绝任何路径穿越片段或绝对路径引用
        String normalizedPath = rawPath.replace('\\', '/').trim();
        if (normalizedPath.startsWith("/") || normalizedPath.contains("..")) {
            return null;
        }

        // 1. 优先精确匹配完整相对路径 + 行号落入白名单切片范围内
        List<RetrievedCodeCandidate> exactMatches = new ArrayList<>();
        for (RetrievedCodeCandidate ev : evidences) {
            if (ev.getFilePath() == null) {
                continue;
            }
            if (ev.getFilePath().equalsIgnoreCase(normalizedPath) && isWithinLineRange(citedStart, citedEnd, ev)) {
                exactMatches.add(ev);
            }
        }
        if (!exactMatches.isEmpty()) {
            return pickBestMatch(exactMatches);
        }

        // 2. 次优：允许短文件名引用（如 [ApiTokenInterceptor.java:L45-L68]），仅在唯一对应单一真实文件路径时放行
        if (!normalizedPath.contains("/")) {
            Map<String, RetrievedCodeCandidate> byFilePath = new LinkedHashMap<>();
            for (RetrievedCodeCandidate ev : evidences) {
                if (ev.getFilePath() == null) {
                    continue;
                }
                if (ev.extractFileName().equalsIgnoreCase(normalizedPath) && isWithinLineRange(citedStart, citedEnd, ev)) {
                    byFilePath.putIfAbsent(ev.getFilePath().toLowerCase(Locale.ROOT), ev);
                }
            }
            if (byFilePath.size() == 1) {
                return byFilePath.values().iterator().next();
            }
        }
        return null;
    }

    private boolean isWithinLineRange(int citedStart, int citedEnd, RetrievedCodeCandidate ev) {
        return citedStart >= ev.getStartLine() && citedEnd <= ev.getEndLine();
    }

    private RetrievedCodeCandidate pickBestMatch(List<RetrievedCodeCandidate> matches) {
        RetrievedCodeCandidate best = matches.get(0);
        for (int i = 1; i < matches.size(); i++) {
            RetrievedCodeCandidate curr = matches.get(i);
            int currSpan = curr.getEndLine() - curr.getStartLine();
            int bestSpan = best.getEndLine() - best.getStartLine();
            // 优先匹配粒度最精细的方法/构造器切片而非整类外层切片
            if (currSpan < bestSpan) {
                best = curr;
            }
        }
        return best;
    }

    private int parsePositiveInt(String digits) {
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    private String cleanExtraSpaces(String text) {
        return text.replaceAll(" {2,}", " ").replaceAll("\n{3,}", "\n\n").trim();
    }

    /**
     * 已通过白名单校验的精确代码行号引用条目。
     *
     * @param tag         规范化引用标记（{@code [filePath:Lstart-Lend]}）
     * @param filePath    仓库内规范 POSIX 相对路径
     * @param fileName    短文件名
     * @param startLine   引用起始行号（1-based）
     * @param endLine     引用结束行号（1-based）
     * @param symbolName  对应 AST 符号名
     * @param symbolType  对应 AST 符号类型
     * @param pointId     关联向量/符号点位 ID
     * @param rerankScore 关联证据 Rerank 精排得分
     */
    public record VerifiedCitation(
            String tag,
            String filePath,
            String fileName,
            int startLine,
            int endLine,
            String symbolName,
            String symbolType,
            String pointId,
            Double rerankScore
    ) {
    }

    /**
     * 白名单校验结果。
     *
     * @param sanitizedAnswer   经规范化与幻觉剥离后的最终回答文本
     * @param verifiedCitations 通过白名单验证的精确行号引用清单
     * @param strippedCitations 被拦截并移除的非法/幻觉引用原文列表
     * @param fallbackAppended  是否因模型漏写引用而追加了白名单兜底参考依据
     */
    public record ValidationResult(
            String sanitizedAnswer,
            List<VerifiedCitation> verifiedCitations,
            List<String> strippedCitations,
            boolean fallbackAppended
    ) {
    }
}

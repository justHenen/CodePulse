package com.codepulse.service.retrieval;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 面向代码库检索的多语言与代码符号感知分词器。
 * <p>
 * 同时支持注解提取（如 {@code @Transactional}）、精确代码标识符与文件名提取（如 {@code ApiTokenInterceptor}、
 * {@code RepoController.java}）、驼峰/下划线拆分及中文 2-gram 词项切分，用于驱动精确符号召回与内存 BM25 打分。
 */
public final class QueryTokenizer {

    private static final Pattern ANNOTATION_PATTERN = Pattern.compile("@[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern CODE_IDENT_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_./#-]{1,120}");
    private static final Pattern NUMBER_CODE_PATTERN = Pattern.compile("\\b[0-9]{3,6}\\b");
    private static final Pattern CJK_SEQ_PATTERN = Pattern.compile("[\\u4E00-\\u9FFF]{2,}");
    private static final Pattern CAMEL_SPLIT_PATTERN = Pattern.compile("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])");

    private static final Set<String> STOP_WORDS = Set.of(
            "the", "and", "for", "with", "that", "this", "from", "are", "was", "were", "how", "what",
            "why", "when", "where", "which", "does", "do", "can", "will", "into", "about", "in", "on",
            "of", "to", "is", "it", "be", "as", "by", "or", "an", "at",
            "请问", "如何", "怎么", "怎样", "什么", "哪些", "这个", "那个", "一下", "帮我", "分析", "解释",
            "介绍", "说明", "项目", "系统", "代码", "哪里", "为什么", "是否", "有没有", "以及", "通过", "使用",
            "实现", "原理", "机制", "流程", "方式", "功能", "逻辑", "进行", "可以", "需要"
    );

    private QueryTokenizer() {
    }

    /**
     * 解析用户检索问题，提取精确注解、代码标识符、数据库检索词项与 BM25 分词集合。
     *
     * @param query 用户提问文本
     * @return 结构化分词结果
     */
    public static ParsedQuery parseQuery(String query) {
        if (query == null || query.isBlank()) {
            return new ParsedQuery(List.of(), List.of(), List.of(), List.of());
        }
        String trimmed = query.trim();
        Set<String> annotations = new LinkedHashSet<>();
        Set<String> exactSymbols = new LinkedHashSet<>();
        Set<String> sqlLookupTerms = new LinkedHashSet<>();
        Set<String> bm25Terms = new LinkedHashSet<>();

        // 1. 提取注解（如 @Transactional、@RestController）
        Matcher annMatcher = ANNOTATION_PATTERN.matcher(trimmed);
        while (annMatcher.find()) {
            String ann = annMatcher.group();
            annotations.add(ann);
            sqlLookupTerms.add(ann);
            String noAt = ann.substring(1);
            exactSymbols.add(noAt);
            addSplitCodeTokens(noAt, bm25Terms);
        }

        // 2. 提取代码标识符、文件路径、类名/方法名（保留原词并做驼峰与下划线拆分）
        Matcher identMatcher = CODE_IDENT_PATTERN.matcher(trimmed);
        while (identMatcher.find()) {
            String raw = stripTrailingPunctuation(identMatcher.group());
            if (raw.length() < 2) {
                continue;
            }
            String lower = raw.toLowerCase(Locale.ROOT);
            if (STOP_WORDS.contains(lower)) {
                continue;
            }
            exactSymbols.add(raw);
            sqlLookupTerms.add(raw);
            bm25Terms.add(lower);

            // 若包含路径或包名/方法分隔符，提取末段短名（如 Foo.java 或 executePipeline）
            String[] segments = raw.split("[/.#]+");
            for (String seg : segments) {
                if (seg.length() >= 2 && !STOP_WORDS.contains(seg.toLowerCase(Locale.ROOT))) {
                    exactSymbols.add(seg);
                    sqlLookupTerms.add(seg);
                    addSplitCodeTokens(seg, bm25Terms);
                }
            }
            addSplitCodeTokens(raw, bm25Terms);
        }

        // 3. 提取 3~6 位数字（如 HTTP 状态码 401/409/503 或业务错误码 50032）
        Matcher numMatcher = NUMBER_CODE_PATTERN.matcher(trimmed);
        while (numMatcher.find()) {
            String code = numMatcher.group();
            exactSymbols.add(code);
            sqlLookupTerms.add(code);
            bm25Terms.add(code);
        }

        // 4. 提取中文连续词段：短语加入 SQL 检索词，2-gram 与 tokenizeDocument 词表严格对齐用于 BM25 打分
        Matcher cjkMatcher = CJK_SEQ_PATTERN.matcher(trimmed);
        while (cjkMatcher.find()) {
            String seq = cjkMatcher.group();
            if (seq.length() <= 4 && !STOP_WORDS.contains(seq)) {
                sqlLookupTerms.add(seq);
                if (seq.length() == 2) {
                    bm25Terms.add(seq);
                }
            }
            for (int i = 0; i <= seq.length() - 2; i++) {
                String bigram = seq.substring(i, i + 2);
                if (!STOP_WORDS.contains(bigram)) {
                    bm25Terms.add(bigram);
                    if (sqlLookupTerms.size() < 12) {
                        sqlLookupTerms.add(bigram);
                    }
                }
            }
        }

        return new ParsedQuery(
                List.copyOf(annotations),
                List.copyOf(exactSymbols),
                limitList(sqlLookupTerms, 10),
                limitList(bm25Terms, 32)
        );
    }

    /**
     * 对候选代码文档正文执行分词（供内存 Okapi BM25 词频统计使用）。
     *
     * @param documentText 文档拼接文本（路径、符号名、签名、注解、代码正文）
     * @return 有序词项列表（保留词频）
     */
    public static List<String> tokenizeDocument(String documentText) {
        if (documentText == null || documentText.isBlank()) {
            return List.of();
        }
        List<String> tokens = new ArrayList<>();

        Matcher identMatcher = CODE_IDENT_PATTERN.matcher(documentText);
        while (identMatcher.find()) {
            String raw = stripTrailingPunctuation(identMatcher.group());
            if (raw.length() < 2) {
                continue;
            }
            String lower = raw.toLowerCase(Locale.ROOT);
            if (!STOP_WORDS.contains(lower)) {
                tokens.add(lower);
            }
            for (String part : raw.split("[_./#-]+")) {
                if (part.isEmpty()) {
                    continue;
                }
                for (String sub : CAMEL_SPLIT_PATTERN.split(part)) {
                    String subLower = sub.toLowerCase(Locale.ROOT);
                    if (subLower.length() >= 2 && !STOP_WORDS.contains(subLower)) {
                        tokens.add(subLower);
                    }
                }
            }
        }

        Matcher numMatcher = NUMBER_CODE_PATTERN.matcher(documentText);
        while (numMatcher.find()) {
            tokens.add(numMatcher.group());
        }

        Matcher cjkMatcher = CJK_SEQ_PATTERN.matcher(documentText);
        while (cjkMatcher.find()) {
            String seq = cjkMatcher.group();
            for (int i = 0; i <= seq.length() - 2; i++) {
                String bigram = seq.substring(i, i + 2);
                if (!STOP_WORDS.contains(bigram)) {
                    tokens.add(bigram);
                }
            }
        }
        return tokens;
    }

    private static void addSplitCodeTokens(String symbol, Set<String> target) {
        if (symbol == null || symbol.isBlank()) {
            return;
        }
        String wholeLower = symbol.toLowerCase(Locale.ROOT);
        if (wholeLower.length() >= 2 && !STOP_WORDS.contains(wholeLower)) {
            target.add(wholeLower);
        }
        for (String part : symbol.split("[_./#-]+")) {
            if (part.isEmpty()) {
                continue;
            }
            for (String sub : CAMEL_SPLIT_PATTERN.split(part)) {
                String subLower = sub.toLowerCase(Locale.ROOT);
                if (subLower.length() >= 2 && !STOP_WORDS.contains(subLower)) {
                    target.add(subLower);
                }
            }
        }
    }

    private static String stripTrailingPunctuation(String raw) {
        int end = raw.length();
        while (end > 0) {
            char ch = raw.charAt(end - 1);
            if (ch == '.' || ch == '/' || ch == '#' || ch == '-') {
                end--;
            } else {
                break;
            }
        }
        return raw.substring(0, end);
    }

    private static List<String> limitList(Set<String> set, int max) {
        List<String> list = new ArrayList<>(Math.min(max, set.size()));
        for (String item : set) {
            if (list.size() >= max) {
                break;
            }
            list.add(item);
        }
        return List.copyOf(list);
    }

    /**
     * 结构化查询解析结果。
     *
     * @param annotations    注解列表（含 {@code @} 前缀）
     * @param exactSymbols   精确代码标识符与文件名列表
     * @param sqlLookupTerms 用于数据库隔离初筛的高区分度关键词列表
     * @param bm25Terms      用于内存 BM25 词频评分的小写/2-gram 词项列表
     */
    public record ParsedQuery(
            List<String> annotations,
            List<String> exactSymbols,
            List<String> sqlLookupTerms,
            List<String> bm25Terms
    ) {
    }
}

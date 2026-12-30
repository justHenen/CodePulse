package com.codepulse.service.eval.retrieval;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * RAG 检索消融实验五组配置定义（1B）。
 * <p>
 * 固定统一检索超参（vectorTopK=20 / keywordTopK=20 / rrfK=60 / rerankCandidateLimit=15 / finalTopK=5），
 * 逐级控制切分策略、召回通道、融合与重排变量，确保可解释、可复现的消融归因。
 */
public enum RetrievalAblationGroup {

    /**
     * A 组：通用行窗（最多 80 行、优先空行断开、重叠 15 行）+ 语义向量单路召回。
     */
    A_GENERIC_VECTOR("A", ChunkingStrategy.GENERIC_LINE_80_15, true, false, false, false,
            "A: 通用行窗(80/15)+向量"),

    /**
     * B 组：Java AST 切分（解析失败回退通用切分）+ 语义向量单路召回。
     */
    B_AST_VECTOR("B", ChunkingStrategy.JAVA_AST, true, false, false, false,
            "B: Java AST+向量"),

    /**
     * C 组：Java AST 切分 + 生产 {@code KeywordSymbolRetriever} 精确符号与 BM25 关键词单路召回。
     */
    C_AST_KEYWORD("C", ChunkingStrategy.JAVA_AST, false, true, false, false,
            "C: Java AST+关键词(BM25/符号)"),

    /**
     * D 组：B 组向量路 + C 组关键词路经生产 {@code RrfFusion}（k=60）倒数排名融合。
     */
    D_AST_RRF("D", ChunkingStrategy.JAVA_AST, true, true, true, false,
            "D: B+C RRF融合(k=60)"),

    /**
     * E 组：D 组 RRF 融合 Top-15 经生产 {@code Rerank} 精排输出 Top-5（瞬态异常平滑降级为 RRF Top-5）。
     */
    E_AST_RRF_RERANK("E", ChunkingStrategy.JAVA_AST, true, true, true, true,
            "E: D+Rerank精排");

    private final String shortCode;
    private final ChunkingStrategy chunkingStrategy;
    private final boolean usesVector;
    private final boolean usesKeyword;
    private final boolean usesRrf;
    private final boolean usesRerank;
    private final String displayName;

    RetrievalAblationGroup(String shortCode,
                           ChunkingStrategy chunkingStrategy,
                           boolean usesVector,
                           boolean usesKeyword,
                           boolean usesRrf,
                           boolean usesRerank,
                           String displayName) {
        this.shortCode = shortCode;
        this.chunkingStrategy = chunkingStrategy;
        this.usesVector = usesVector;
        this.usesKeyword = usesKeyword;
        this.usesRrf = usesRrf;
        this.usesRerank = usesRerank;
        this.displayName = displayName;
    }

    /**
     * 获取短组号（A/B/C/D/E）。
     */
    public String shortCode() {
        return shortCode;
    }

    /**
     * 获取该实验组使用的切片索引策略。
     */
    public ChunkingStrategy chunkingStrategy() {
        return chunkingStrategy;
    }

    /**
     * 是否启用语义向量召回路。
     */
    public boolean usesVector() {
        return usesVector;
    }

    /**
     * 是否启用关键词与精确符号召回路。
     */
    public boolean usesKeyword() {
        return usesKeyword;
    }

    /**
     * 是否启用 RRF 融合。
     */
    public boolean usesRrf() {
        return usesRrf;
    }

    /**
     * 是否启用 Rerank 精排。
     */
    public boolean usesRerank() {
        return usesRerank;
    }

    /**
     * 获取中文展示名称。
     */
    public String displayName() {
        return displayName;
    }

    /**
     * 按短组号（A-E）或枚举名解析实验组。
     *
     * @param raw 组号文本
     * @return 对应实验组枚举
     */
    public static RetrievalAblationGroup parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("实验组标识不能为空");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (RetrievalAblationGroup group : values()) {
            if (group.shortCode.equals(normalized) || group.name().equals(normalized)) {
                return group;
            }
        }
        throw new IllegalArgumentException("未知的消融实验组: " + raw);
    }

    /**
     * 按逗号分隔字符串解析多个实验组；留空时返回全部五组（A-E）。
     *
     * @param csv 逗号分隔组号（如 {@code "A,B,D,E"}）
     * @return 有序实验组列表
     */
    public static List<RetrievalAblationGroup> parseList(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of(values());
        }
        return Arrays.stream(csv.split(","))
                .map(String::trim)
                .filter(s -> !s.isBlank())
                .map(RetrievalAblationGroup::parse)
                .distinct()
                .toList();
    }

    /**
     * 切片索引策略定义（6 套索引 = 3 仓 × 2 策略）。
     */
    public enum ChunkingStrategy {
        /**
         * 通用行窗切分：最多 80 行、尾部 15 行内优先空行断开、重叠 15 行（复用 {@code GenericCodeSplitter}）。
         */
        GENERIC_LINE_80_15("generic-line-80-15", "通用行窗(最多80行/优先空行/重叠15行)"),

        /**
         * Java 深度 AST 切分：按类/接口/枚举/Record/方法/构造器边界切分，解析失败回退通用切分（复用 {@code JavaAstCodeParser}）。
         */
        JAVA_AST("java-ast", "Java AST(解析失败回退通用切分)");

        private final String code;
        private final String displayName;

        ChunkingStrategy(String code, String displayName) {
            this.code = code;
            this.displayName = displayName;
        }

        /**
         * 获取策略短标识。
         */
        public String code() {
            return code;
        }

        /**
         * 获取中文展示名称。
         */
        public String displayName() {
            return displayName;
        }
    }
}

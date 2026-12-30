package com.codepulse.service.eval.retrieval;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RAG 检索消融实验正式评测数据集模型与加载器（1A）。
 * <p>
 * 从类路径 {@code /eval/retrieval/dataset.json} 加载固定仓库 Commit SHA、60 道中文架构与代码理解问题
 * 及对应的文件路径、精确起止行号与符号证据定义。
 */
public final class RetrievalEvalDataset {

    /**
     * 评测数据集类路径位置。
     */
    public static final String DATASET_RESOURCE_PATH = "/eval/retrieval/dataset.json";

    private RetrievalEvalDataset() {
    }

    /**
     * 加载正式检索评测集。
     *
     * @param objectMapper Jackson 序列化器
     * @return 解析后的数据集根对象
     */
    public static DatasetDocument load(ObjectMapper objectMapper) {
        try (InputStream in = RetrievalEvalDataset.class.getResourceAsStream(DATASET_RESOURCE_PATH)) {
            if (in == null) {
                throw new IllegalStateException("找不到检索评测集资源文件: " + DATASET_RESOURCE_PATH);
            }
            return objectMapper.readValue(in, DatasetDocument.class);
        } catch (IOException ex) {
            throw new IllegalStateException("解析检索评测集失败: " + ex.getMessage(), ex);
        }
    }

    /**
     * 构建 {@code repoKey -> RepoTarget} 查找表。
     *
     * @param document 数据集根对象
     * @return 保序仓库映射表
     */
    public static Map<String, RepoTarget> indexRepositories(DatasetDocument document) {
        Map<String, RepoTarget> map = new LinkedHashMap<>();
        if (document != null && document.repositories() != null) {
            for (RepoTarget repo : document.repositories()) {
                map.put(repo.repoKey(), repo);
            }
        }
        return map;
    }

    /**
     * 评测集题型分类（每仓严格 4/6/4/4/2，共 20 题；三仓合计 60 题）。
     */
    public enum QuestionCategory {
        /**
         * 精确符号定位（类名、方法名、注解等显式符号查询）。
         */
        EXACT_SYMBOL("精确符号"),

        /**
         * 自然语义查询（不直接给出英文精确符号名，考察跨语种语义召回）。
         */
        NATURAL_SEMANTIC("自然语义"),

        /**
         * 核心执行流程查询（考察方法整体结构与多步骤控制流）。
         */
        WORKFLOW("流程"),

        /**
         * 跨文件协作链路查询（至少包含 2 个不同文件的必需证据）。
         */
        CROSS_FILE("跨文件"),

        /**
         * 异常与边界条件查询（超时、校验、容错与异常抛出路径）。
         */
        EXCEPTION_BOUNDARY("异常边界");

        private final String displayName;

        QuestionCategory(String displayName) {
            this.displayName = displayName;
        }

        /**
         * 获取中文分类显示名称。
         *
         * @return 中文分类名
         */
        public String displayName() {
            return displayName;
        }
    }

    /**
     * 数据集 JSON 根模型。
     *
     * @param schemaVersion 数据集结构版本
     * @param description   数据集说明
     * @param repositories  固定目标仓库清单
     * @param questions     正式评测问题列表
     */
    public record DatasetDocument(
            String schemaVersion,
            String description,
            List<RepoTarget> repositories,
            List<EvalQuestion> questions
    ) {
    }

    /**
     * 目标评测仓库固定快照定义。
     *
     * @param repoKey   仓库唯一标识（如 {@code brettwooldridge/HikariCP}）
     * @param localDir  本地克隆目录相对路径（如 {@code work/eval/HikariCP}）
     * @param repoId    评测隔离用逻辑仓库主键 ID
     * @param commitSha 固定的 40 位十六进制历史 Commit SHA
     */
    public record RepoTarget(
            String repoKey,
            String localDir,
            Long repoId,
            String commitSha
    ) {
    }

    /**
     * 单条正式检索评测问题定义。
     *
     * @param id        全局唯一题号（如 {@code HIKARI-01}）
     * @param repoKey   所属仓库标识
     * @param commitSha 所属固定 Commit SHA
     * @param category  题型分类
     * @param question  中文自然语言或代码符号提问
     * @param evidences 标准证据列表（用于自动命中与按证据去重 Recall 计算）
     */
    public record EvalQuestion(
            String id,
            String repoKey,
            String commitSha,
            QuestionCategory category,
            String question,
            List<EvidenceSpec> evidences
    ) {
        /**
         * 返回本题目全部必需证据列表。
         *
         * @return 必需证据列表
         */
        public List<EvidenceSpec> requiredEvidences() {
            if (evidences == null) {
                return List.of();
            }
            return evidences.stream().filter(EvidenceSpec::required).toList();
        }
    }

    /**
     * 单条标准证据定义。
     *
     * @param evidenceId      题内唯一证据编号（如 {@code E1}）
     * @param filePath        仓库内 POSIX 相对路径
     * @param startLine       关键起始行号（1-based，含）
     * @param endLine         关键结束行号（1-based，含）
     * @param symbolName      关键符号名（类、方法或内部类短名）
     * @param required        是否为必需证据
     * @param expectedSnippet 关键行区间内必须出现的源码特征片段（供真实 Git 树校验）
     */
    public record EvidenceSpec(
            String evidenceId,
            String filePath,
            int startLine,
            int endLine,
            String symbolName,
            boolean required,
            String expectedSnippet
    ) {
    }
}

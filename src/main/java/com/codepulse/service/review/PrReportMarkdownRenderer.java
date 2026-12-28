package com.codepulse.service.review;

import com.codepulse.dto.PrReviewContextVO;
import com.codepulse.dto.PrReviewFindingVO;
import com.codepulse.enums.ReviewDimension;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * GitHub PR 智能 Code Review Markdown 报告渲染器。
 * <p>
 * 将结构化四维度缺陷清单、严重级别统计与调用链增强上下文渲染为可下载分享的中文 Markdown 报告。
 */
@Component
public class PrReportMarkdownRenderer {

    private static final DateTimeFormatter ISO_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss XXX");

    /**
     * 渲染完整 Markdown 审查报告正文。
     *
     * @param reviewId        审查任务 ID
     * @param prData          GitHub PR 元信息
     * @param enrichedContext 上下文增强结果
     * @param reviewResult    评审引擎产出结论
     * @param contexts        召回上下文摘要列表
     * @param costMs          审查总耗时（毫秒）
     * @return 标准 UTF-8 Markdown 报告正文
     */
    public String render(String reviewId,
                         GitHubPrClient.GitHubPrData prData,
                         PrContextEnricher.EnrichedPrContext enrichedContext,
                         PrReviewEngine.ReviewEngineResult reviewResult,
                         List<PrReviewContextVO> contexts,
                         long costMs) {
        StringBuilder md = new StringBuilder();
        md.append("# CodePulse PR 智能 Code Review 报告\n\n");
        md.append("> 生成时间：").append(OffsetDateTime.now().format(ISO_FORMAT))
                .append(" · 审查编号：`").append(reviewId).append("` · 耗时：`").append(costMs).append("ms`\n\n");

        // 1. PR 基本信息表
        md.append("## 1. PR 变更概览\n\n");
        md.append("| 项目 | 详情 |\n");
        md.append("| :--- | :--- |\n");
        md.append("| 仓库 | `").append(safeMd(prData.repoKey())).append("` |\n");
        md.append("| Pull Request | [#").append(prData.prNumber()).append(" ")
                .append(safeMd(prData.title())).append("](").append(prData.prUrl()).append(") |\n");
        md.append("| 作者 | `").append(safeMd(prData.author())).append("` |\n");
        md.append("| 分支流向 | `").append(safeMd(prData.headBranch())).append("` → `").append(safeMd(prData.baseBranch())).append("` |\n");
        md.append("| 变更规模 | `").append(prData.changedFileCount()).append("` 个文件（`+").append(prData.additions())
                .append("` / `-").append(prData.deletions()).append("`） |\n");
        md.append("| 上下文模式 | `").append(enrichedContext.contextMode()).append("`");
        if (!enrichedContext.indexedCommitSha().isBlank()) {
            md.append("（基线 Commit：`").append(shortSha(enrichedContext.indexedCommitSha())).append("`，召回 ")
                    .append(contexts.size()).append(" 条调用链/配置上下文）");
        }
        md.append(" |\n");
        md.append("| 总体风险等级 | **").append(reviewResult.riskLevel()).append("**（P0: `")
                .append(reviewResult.p0Count()).append("` / P1: `")
                .append(reviewResult.p1Count()).append("` / P2: `")
                .append(reviewResult.p2Count()).append("`） |\n\n");

        // 2. 总体结论摘要
        md.append("## 2. 总体审查结论\n\n");
        md.append(reviewResult.summary()).append("\n\n");

        // 3. 四维度缺陷统计表
        Map<ReviewDimension, Integer> dimCounts = new EnumMap<>(ReviewDimension.class);
        for (ReviewDimension d : ReviewDimension.values()) {
            dimCounts.put(d, 0);
        }
        for (PrReviewFindingVO f : reviewResult.findings()) {
            ReviewDimension dim = ReviewDimension.normalize(f.getDimension());
            dimCounts.merge(dim, 1, Integer::sum);
        }
        md.append("## 3. 四维度缺陷分布\n\n");
        md.append("| 审查维度 | 命中数量 |\n");
        md.append("| :--- | :---: |\n");
        for (ReviewDimension dim : ReviewDimension.values()) {
            md.append("| ").append(dim.getDisplayName()).append("（`").append(dim.name()).append("`） | ")
                    .append(dimCounts.get(dim)).append(" |\n");
        }
        md.append("\n");

        // 4. P0 / P1 / P2 详细缺陷清单
        md.append("## 4. 缺陷清单与修复建议（P0 / P1 / P2）\n\n");
        if (reviewResult.findings().isEmpty()) {
            md.append("本次 PR 经四维度审查未检出明显缺陷，可结合人工单元测试验收后合入。\n\n");
        } else {
            int idx = 1;
            for (PrReviewFindingVO f : reviewResult.findings()) {
                md.append("### ").append(idx++).append(". [").append(f.getSeverity()).append(" · ")
                        .append(f.getDimensionLabel()).append("] ").append(safeMd(f.getTitle())).append("\n\n");
                if (f.getCitationTag() != null && !f.getCitationTag().isBlank()) {
                    md.append("- **代码定位**：`").append(f.getCitationTag()).append("`\n");
                }
                md.append("- **问题分析**：").append(f.getEvidence()).append("\n");
                md.append("- **修复建议**：").append(f.getSuggestion()).append("\n\n");
            }
        }

        // 5. 自动召回的调用链与关联配置上下文
        md.append("## 5. 自动召回的增强上下文清单\n\n");
        if (contexts.isEmpty()) {
            md.append("本次审查运行于 `DIFF_ONLY` 模式（仓库尚未索引或未命中关联符号）。建议先在 CodePulse 提交该仓库索引以解锁调用方/被调用方/关联配置联动审查。\n");
        } else {
            md.append("| 关联类型 | 精确位置 | 符号 | 召回依据 |\n");
            md.append("| :--- | :--- | :--- | :--- |\n");
            for (PrReviewContextVO ctx : contexts) {
                md.append("| `").append(safeMd(ctx.getRelationType())).append("` | `")
                        .append(safeMd(ctx.getCitationTag())).append("` | `")
                        .append(safeMd(ctx.getQualifiedName() == null || ctx.getQualifiedName().isBlank()
                                ? ctx.getSymbolName() : ctx.getQualifiedName())).append("` | ")
                        .append(safeMd(ctx.getReason())).append(" |\n");
            }
        }
        return md.toString();
    }

    private String safeMd(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace("|", "\\|").replace("\r", " ").replace("\n", " ").trim();
    }

    private String shortSha(String sha) {
        if (sha == null) {
            return "";
        }
        return sha.length() <= 8 ? sha : sha.substring(0, 8);
    }
}

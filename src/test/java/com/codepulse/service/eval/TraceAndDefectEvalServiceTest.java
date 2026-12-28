package com.codepulse.service.eval;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.codepulse.dto.PrReviewFindingVO;
import com.codepulse.dto.TraceSummaryVO;
import com.codepulse.entity.PipelineTrace;
import com.codepulse.enums.ReviewSeverity;
import com.codepulse.mapper.PipelineTraceMapper;
import com.codepulse.service.review.PrContextEnricher;
import com.codepulse.service.review.PrReviewEngine;
import com.codepulse.service.review.UnifiedDiffParser;
import com.codepulse.service.trace.PipelineTraceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 全链路异步 Trace 聚合统计与 30 题缺陷注入黄金评测集离线验证测试。
 */
@ExtendWith(MockitoExtension.class)
class TraceAndDefectEvalServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final GoldenDefectDataset dataset = new GoldenDefectDataset();
    private final UnifiedDiffParser diffParser = new UnifiedDiffParser();

    @Mock
    private PipelineTraceMapper pipelineTraceMapper;

    @Mock
    private PrReviewEngine prReviewEngine;

    @BeforeAll
    static void initMyBatisLambdaCache() {
        MybatisConfiguration cfg = new MybatisConfiguration();
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(cfg, ""), PipelineTrace.class);
    }

    @Test
    void shouldAggregatePipelineTraceMetricsAccurately() {
        PipelineTraceService traceService = new PipelineTraceService(pipelineTraceMapper, objectMapper);

        when(pipelineTraceMapper.selectList(any())).thenReturn(List.of(
                PipelineTrace.builder().traceId("tr-1").scene("QA_STREAM").cacheHit(false).refused(false)
                        .retrievalCostMs(200L).ttftMs(450L).totalCostMs(1200L).build(),
                PipelineTrace.builder().traceId("tr-2").scene("QA_STREAM").cacheHit(false).refused(true)
                        .retrievalCostMs(180L).ttftMs(0L).totalCostMs(190L).build(),
                PipelineTrace.builder().traceId("tr-3").scene("QA_STREAM").cacheHit(true).refused(false)
                        .retrievalCostMs(2L).ttftMs(300L).totalCostMs(900L).build(),
                PipelineTrace.builder().traceId("tr-4").scene("PR_REVIEW").cacheHit(false).refused(false)
                        .retrievalCostMs(0L).ttftMs(0L).totalCostMs(3000L).build()
        ));

        TraceSummaryVO summary = traceService.getSummary();
        assertThat(summary.getTotalRequests()).isEqualTo(4);
        assertThat(summary.getQaRequests()).isEqualTo(3);
        assertThat(summary.getPrReviewRequests()).isEqualTo(1);
        assertThat(summary.getCacheHitCount()).isEqualTo(1);
        assertThat(summary.getCacheHitRate()).isEqualTo(0.3333d);
        assertThat(summary.getRefusedCount()).isEqualTo(1);
        assertThat(summary.getAvgRetrievalCostMs()).isEqualTo(127L);
        assertThat(summary.getAvgCacheHitRetrievalCostMs()).isEqualTo(2L);
        assertThat(summary.getAvgCacheMissRetrievalCostMs()).isEqualTo(190L);
        assertThat(summary.getAvgTtftMs()).isEqualTo(375L);
    }

    @Test
    void shouldValidateAll30GoldenDefectCasesParseCleanlyAndEvaluateReviewOutputs() {
        List<GoldenDefectDataset.GoldenDefectCase> allCases = dataset.getAllCases();
        assertThat(allCases).hasSize(30);

        long p0Count = allCases.stream().filter(c -> c.expectedSeverity() == ReviewSeverity.P0).count();
        long crossFileCases = allCases.stream().filter(c -> !c.injectedContexts().isEmpty()).count();
        assertThat(p0Count).isGreaterThanOrEqualTo(12);
        assertThat(crossFileCases).isGreaterThanOrEqualTo(5);

        // 验证全部 30 道黄金样本 Unified Diff 均可被正常解析出有效变更行
        for (GoldenDefectDataset.GoldenDefectCase testCase : allCases) {
            List<UnifiedDiffParser.ParsedDiffFile> parsed = diffParser.parseFiles(testCase.prData().files());
            assertThat(parsed).hasSize(1);
            assertThat(parsed.get(0).skipped()).isFalse();
            assertThat(parsed.get(0).newChangedRanges()).isNotEmpty();
        }

        // 模拟两题离线评估计分（1 检出 1 漏检）
        GoldenDefectDataset.GoldenDefectCase c1 = allCases.get(0);
        GoldenDefectDataset.GoldenDefectCase c2 = allCases.get(1);
        when(prReviewEngine.review(any(), any(), any()))
                .thenReturn(new PrReviewEngine.ReviewEngineResult(
                        "检出事务失效", "HIGH",
                        List.of(PrReviewFindingVO.builder()
                                .severity("P0")
                                .dimension("CONCURRENCY_TRANSACTION")
                                .title("同类自调用导致 @Transactional 事务失效")
                                .evidence("绕过 Spring AOP 代理")
                                .suggestion("拆分 Service Bean")
                                .build()),
                        1, 0, 0))
                .thenReturn(new PrReviewEngine.ReviewEngineResult("未发现问题", "CLEAN", List.of(), 0, 0, 0));

        int detected = 0;
        for (GoldenDefectDataset.GoldenDefectCase tc : List.of(c1, c2)) {
            PrContextEnricher.EnrichedPrContext ctx = new PrContextEnricher.EnrichedPrContext(
                    "CONTEXT_ENHANCED", 0L, "eval-baseline", tc.injectedContexts());
            PrReviewEngine.ReviewEngineResult res = prReviewEngine.review(
                    tc.prData(), diffParser.parseFiles(tc.prData().files()), ctx);
            boolean hit = res.findings().stream().anyMatch(f -> {
                String text = (f.getTitle() + " " + f.getEvidence() + " " + f.getSuggestion()).toLowerCase(Locale.ROOT);
                return tc.matchKeywords().stream().anyMatch(kw -> text.contains(kw.toLowerCase(Locale.ROOT)));
            });
            if (hit) {
                detected++;
            }
        }
        assertThat(detected).isEqualTo(1);
    }
}

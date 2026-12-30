package com.codepulse.service.eval.retrieval;

import com.codepulse.config.AiProperties;
import com.codepulse.service.parser.GenericCodeSplitter;
import com.codepulse.service.parser.JavaAstCodeParser;
import com.codepulse.service.retrieval.SiliconFlowRerankService;
import com.codepulse.service.security.AiConcurrencyGuard;
import com.codepulse.service.vector.EmbeddingService;
import com.codepulse.service.vector.QdrantVectorService;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 1C 真实 RAG 检索消融评测 JUnit 入口（不启动 Spring 上下文，纯构造器装配）。
 * <p>
 * 仅在显式传入 {@code -Dcodepulse.retrieval.eval.live=true} 时运行；默认 {@code mvn -o test} 离线回归自动跳过。
 * <ul>
 *     <li>仅从进程环境变量读取 {@code SILICONFLOW_API_KEY} 与 {@code CODEPULSE_EVAL_DB_PASSWORD}，绝不读取 {@code .env}；</li>
 *     <li>固定硅基流动官方地址 {@code https://api.siliconflow.cn/v1}，仅使用免费 {@code BAAI/bge-m3} 与
 *         {@code BAAI/bge-reranker-v2-m3}，严禁 Chat 与 Pro 模型；</li>
 *     <li>连接隔离 MySQL（{@code 127.0.0.1:13308/cp_eval_1c}，独立短会话 + {@code LocalCacheScope.STATEMENT}）与
 *         隔离 Qdrant（{@code 127.0.0.1:16335}，同集合 {@code cp_eval_1c} 独立 {@code repoId} 隔离），关闭 Redis 缓存；</li>
 *     <li>复用 1B 严格筛选参数（{@code repos}/{@code questions}/{@code groups}），支持先单仓少量题冒烟再全量 60×5=300 条；</li>
 *     <li>输出明确标识 {@code REAL_LIVE_EVAL_1C} 的 JSON 与 Markdown 报告到 {@code target/eval-retrieval/live/}。</li>
 * </ul>
 */
@EnabledIfSystemProperty(named = "codepulse.retrieval.eval.live", matches = "true")
class RetrievalLiveEvalTest {

    @Test
    void shouldRunReal1cRetrievalAblationEvalOnIsolatedMySqlAndQdrant() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper();
        RetrievalLiveEvalConfig config = RetrievalLiveEvalConfig.fromSystem();
        RetrievalEvalDataset.DatasetDocument dataset = RetrievalEvalDataset.load(objectMapper);
        RetrievalAblationRunner.RunSelection selection = RetrievalOfflineFullSuiteTest.parseAndValidateSelection(
                dataset,
                System.getProperty(RetrievalOfflineFullSuiteTest.PROP_REPOS, ""),
                System.getProperty(RetrievalOfflineFullSuiteTest.PROP_QUESTIONS, ""),
                System.getProperty(RetrievalOfflineFullSuiteTest.PROP_GROUPS, "")
        );

        AiProperties aiProperties = config.toAiProperties();
        OkHttpClient okHttpClient = new OkHttpClient.Builder()
                .connectTimeout(Duration.ofSeconds(15))
                .readTimeout(Duration.ofSeconds(120))
                .writeTimeout(Duration.ofSeconds(60))
                .build();

        AiConcurrencyGuard concurrencyGuard = new AiConcurrencyGuard(config.toCodePulseProperties());
        EmbeddingService embeddingService = new EmbeddingService(aiProperties, concurrencyGuard);
        QdrantVectorService qdrantVectorService = new QdrantVectorService(aiProperties, okHttpClient, objectMapper);
        SiliconFlowRerankService rerankService = new SiliconFlowRerankService(aiProperties, okHttpClient, objectMapper);

        LiveEvalVectorCache vectorCache = new LiveEvalVectorCache(config.vectorCacheDir());
        LiveEvalQueryCheckpointStore checkpointStore = new LiveEvalQueryCheckpointStore(config.checkpointDir(), objectMapper);

        try (LiveEvalStorageAdapter.StandaloneMySqlSymbolRepository symbolRepo =
                     new LiveEvalStorageAdapter.StandaloneMySqlSymbolRepository(config)) {
            RetrievalAblationPorts.VectorSearchPort vectorPort =
                    new LiveEvalStorageAdapter.ScopedLiveVectorAdapter(embeddingService, qdrantVectorService, config);
            RetrievalAblationPorts.KeywordSearchPort keywordPort =
                    LiveEvalStorageAdapter.createLiveKeywordPort(symbolRepo, objectMapper);
            RetrievalAblationPorts.RerankPort rerankPort =
                    new LiveEvalStorageAdapter.ResilientLiveRerankAdapter(rerankService, config);

            LiveEvalOrchestrator orchestrator = new LiveEvalOrchestrator(
                    config,
                    new JavaAstCodeParser(),
                    new GenericCodeSplitter(),
                    embeddingService,
                    qdrantVectorService,
                    symbolRepo,
                    vectorPort,
                    keywordPort,
                    rerankPort,
                    vectorCache,
                    checkpointStore,
                    objectMapper,
                    repo -> GitTreeSourceLoader.loadMainJavaFiles(Path.of(repo.localDir()), repo.commitSha())
            );

            LiveEvalOrchestrator.LiveEvalOutcome outcome = orchestrator.execute(dataset, selection);

            int expectedQuestions = (int) dataset.questions().stream()
                    .filter(q -> selection.repoKeys().isEmpty() || selection.repoKeys().contains(q.repoKey()))
                    .filter(q -> selection.questionIds().isEmpty() || selection.questionIds().contains(q.id()))
                    .count();
            int expectedGroups = selection.groups().isEmpty()
                    ? RetrievalAblationGroup.values().length
                    : selection.groups().size();

            assertThat(outcome.executionMode()).isEqualTo(LiveEvalOrchestrator.EXECUTION_MODE_REAL_LIVE_1C);
            assertThat(outcome.totalRunCount()).isEqualTo(expectedQuestions * expectedGroups);
            assertThat(outcome.reportPaths().latestJson()).exists();
            assertThat(outcome.reportPaths().latestMarkdown()).exists();
        } finally {
            okHttpClient.dispatcher().executorService().shutdown();
            okHttpClient.connectionPool().evictAll();
        }
    }
}

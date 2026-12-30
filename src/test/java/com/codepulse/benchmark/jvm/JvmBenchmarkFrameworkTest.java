package com.codepulse.benchmark.jvm;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.service.parser.GenericCodeSplitter;
import com.codepulse.service.parser.JavaAstCodeParser;
import com.codepulse.service.parser.ParsedCodeChunk;
import com.codepulse.service.parser.RepositoryCodeParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2A JVM 性能实验框架轻量自动化验证测试。
 * <p>
 * 默认随 {@code mvn -o test -Dspring.config.name=codepulse-offline-test} 运行，
 * 毫秒级校验切片/指纹/向量/输入顺序可重复性、先全量文本构建再指纹复用、故障回退、
 * 批次与序列化消费边界、合成扩增命名空间隔离以及 GC 日志时间窗解析。
 */
class JvmBenchmarkFrameworkTest {

    @Test
    void shouldProduceRepeatableChunksFingerprintsVectorsAndRespectBatchBounds(@TempDir Path corpusDir) throws Exception {
        writeSampleCorpus(corpusDir, 25);

        try (BenchmarkPipelineHarness harness = new BenchmarkPipelineHarness(2000)) {
            BenchmarkPipelineHarness.TaskRunRequest req1 = new BenchmarkPipelineHarness.TaskRunRequest(
                    10L, "benchmark/sample", 1L, "job-rep-1", corpusDir, "sha-fixed-001",
                    true, BenchmarkPipelineHarness.OldVersionSnapshot.empty(), false, true);
            BenchmarkPipelineHarness.TaskRunRequest req2 = new BenchmarkPipelineHarness.TaskRunRequest(
                    10L, "benchmark/sample", 2L, "job-rep-2", corpusDir, "sha-fixed-001",
                    true, BenchmarkPipelineHarness.OldVersionSnapshot.empty(), false, true);

            BenchmarkPipelineHarness.TaskRunMetrics m1 = harness.runSingleIndexTask(req1);
            BenchmarkPipelineHarness.TaskRunMetrics m2 = harness.runSingleIndexTask(req2);

            assertThat(m1.fileCount()).isEqualTo(25);
            assertThat(m1.chunkCount()).isGreaterThan(64);
            // 顺序、切片数、pointId、contentHash、确定性向量、序列化字节数完全可重复
            assertThat(m2.fileCount()).isEqualTo(m1.fileCount());
            assertThat(m2.chunkCount()).isEqualTo(m1.chunkCount());
            assertThat(m2.capturedPointIds()).isEqualTo(m1.capturedPointIds());
            assertThat(m2.capturedContentHashes()).isEqualTo(m1.capturedContentHashes());
            assertThat(m2.embeddingTextBuiltChars()).isEqualTo(m1.embeddingTextBuiltChars());
            assertThat(m2.qdrantSerializedBytes()).isEqualTo(m1.qdrantSerializedBytes());
            assertThat(m1.capturedVectorSamples()).isNotEmpty();
            for (int i = 0; i < m1.capturedVectorSamples().size(); i++) {
                float[] v1 = m1.capturedVectorSamples().get(i);
                float[] v2 = m2.capturedVectorSamples().get(i);
                assertThat(v1).hasSize(BenchmarkPipelineHarness.VECTOR_DIM);
                assertThat(Arrays.equals(v1, v2)).isTrue();
            }

            // 验证生产批次边界：Embedding 16 批、Qdrant 64 批真实序列化、MySQL 200 批
            long expectedEmbedBatches = (m1.chunkCount() + 15L) / 16L;
            long expectedQdrantBatches = (m1.chunkCount() + 63L) / 64L;
            long expectedMysqlBatches = (m1.chunkCount() + 199L) / 200L;
            assertThat(m1.embeddingBatches()).isEqualTo(expectedEmbedBatches);
            assertThat(m1.qdrantBatches()).isEqualTo(expectedQdrantBatches);
            assertThat(m1.qdrantSerializedBytes()).isGreaterThan(0L);
            assertThat(m1.mysqlBatches()).isEqualTo(expectedMysqlBatches);
            assertThat(m1.mysqlRows()).isEqualTo(m1.chunkCount());
        }
    }

    @Test
    void shouldHonorControlledReuseRatesAndFallbackGracefullyOnRetrieveFailure(@TempDir Path corpusDir) throws Exception {
        writeSampleCorpus(corpusDir, 12);

        BenchmarkPipelineHarness.OldVersionSnapshot fullOld =
                BenchmarkPipelineHarness.prepareOldVersionSnapshot(corpusDir, 10L, "old-sha-001", 2000);
        BenchmarkPipelineHarness.OldVersionSnapshot halfOld =
                BenchmarkPipelineHarness.sliceControlledReuseSnapshot(fullOld, 50);

        try (BenchmarkPipelineHarness harness = new BenchmarkPipelineHarness(2000)) {
            // 100% 复用：生产代码仍先全量 buildEmbeddingText(4000)，再 100% 复用跳过 Embedding API
            BenchmarkPipelineHarness.TaskRunMetrics m100 = harness.runSingleIndexTask(
                    new BenchmarkPipelineHarness.TaskRunRequest(
                            10L, "benchmark/reuse", 11L, "job-reuse-100", corpusDir, "new-sha-002",
                            false, fullOld, false, false));
            assertThat(m100.embeddingTextBuiltCount()).isEqualTo(m100.chunkCount());
            assertThat(m100.reusedChunkCount()).isEqualTo(m100.chunkCount());
            assertThat(m100.embeddedChunkCount()).isZero();
            assertThat(m100.embeddingBatches()).isZero();
            assertThat(m100.qdrantSerializedBytes()).isGreaterThan(0L);

            // 50% 受控复用
            BenchmarkPipelineHarness.TaskRunMetrics m50 = harness.runSingleIndexTask(
                    new BenchmarkPipelineHarness.TaskRunRequest(
                            10L, "benchmark/reuse", 12L, "job-reuse-50", corpusDir, "new-sha-003",
                            false, halfOld, false, false));
            assertThat(m50.reusedChunkCount()).isEqualTo(halfOld.oldSymbols().size());
            assertThat(m50.embeddedChunkCount()).isEqualTo(m50.chunkCount() - halfOld.oldSymbols().size());
            assertThat(m50.embeddingTextBuiltCount()).isEqualTo(m50.chunkCount());

            // 模拟 Qdrant 取回旧向量异常：平滑回退为全量向量化，复用数为 0 且任务成功
            BenchmarkPipelineHarness.TaskRunMetrics fallback = harness.runSingleIndexTask(
                    new BenchmarkPipelineHarness.TaskRunRequest(
                            10L, "benchmark/reuse", 13L, "job-fallback", corpusDir, "new-sha-004",
                            false, fullOld, true, false));
            assertThat(fallback.reusedChunkCount()).isZero();
            assertThat(fallback.embeddedChunkCount()).isEqualTo(fallback.chunkCount());
            assertThat(fallback.embeddingBatches()).isEqualTo((fallback.chunkCount() + 15L) / 16L);
        }
    }

    @Test
    void shouldMatchZeroAllocEmbeddingTextLengthCalculationExactly(@TempDir Path corpusDir) throws Exception {
        writeSampleCorpus(corpusDir, 5);
        CodePulseProperties props = new CodePulseProperties();
        RepositoryCodeParser parser = new RepositoryCodeParser(props, new JavaAstCodeParser(), new GenericCodeSplitter());
        RepositoryCodeParser.RepoParseResult parsed = parser.parseRepository(corpusDir);

        assertThat(parsed.chunks()).isNotEmpty();
        for (ParsedCodeChunk chunk : parsed.chunks()) {
            int exact = chunk.buildEmbeddingText(BenchmarkPipelineHarness.EMBEDDING_MAX_CHARS).length();
            int computed = BenchmarkPipelineHarness.computeEmbeddingTextLength(
                    chunk, BenchmarkPipelineHarness.EMBEDDING_MAX_CHARS);
            assertThat(computed).isEqualTo(exact);
        }
    }

    @Test
    void shouldIsolateSyntheticShardsByPackageAndPathAndFilterGcLogByMeasureWindow() {
        String source = "package com.demo.core;\npublic class Foo { public int bar() { return 1; } }\n";
        String shard1 = BenchmarkCorpusManager.rewriteSourceForShard(source, "benchshard001");
        String shard2 = BenchmarkCorpusManager.rewriteSourceForShard(source, "benchshard002");

        assertThat(shard1).contains("package benchshard001.com.demo.core;");
        assertThat(shard2).contains("package benchshard002.com.demo.core;");
        assertThat(shard1).isNotEqualTo(shard2);

        List<String> sampleGcLines = List.of(
                "[2026-12-30T15:00:01.100+0800][1.200s][info][gc] GC(0) Pause Young (Normal) (G1 Evacuation Pause) 120M->24M(512M) 6.500ms",
                "[2026-12-30T15:00:04.190+0800][4.190s][info][gc,start] GC(1) Pause Young (Prepare Mixed) (G1 Humongous Allocation)",
                "[2026-12-30T15:00:04.200+0800][4.200s][info][gc] GC(1) Pause Young (Prepare Mixed) (G1 Humongous Allocation) 210M->48M(512M) 9.200ms",
                "[2026-12-30T15:00:04.800+0800][4.800s][info][gc] GC(2) Pause Remark 180M->160M(512M) 1.500ms",
                "[2026-12-30T15:00:04.900+0800][4.900s][info][gc] GC(2) Pause Cleanup 160M->155M(512M) 0.300ms",
                "[2026-12-30T15:00:05.300+0800][5.300s][info][gc] GC(3) Pause Young (Mixed) (G1 Evacuation Pause) (Evacuation Failure) 280M->64M(512M) 14.800ms",
                "[2026-12-30T15:00:05.310+0800][5.310s][info][safepoint] Safepoint \"G1CollectForAllocation\", Time since last: 1000000 ns, Reaching safepoint: 50000 ns, At safepoint: 14800000 ns, Total: 15000000 ns",
                "[2026-12-30T15:00:09.900+0800][9.900s][info][gc] GC(4) Pause Full (G1 Compaction Pause) 480M->100M(512M) 88.000ms"
        );

        BenchmarkModels.GcSummary summary = GcAndJfrAnalyzer.parseGcLogLines("sample.gc.log", sampleGcLines, 3.0d, 7.0d);
        assertThat(summary.totalGcCount()).isEqualTo(4);
        assertThat(summary.youngGcCount()).isEqualTo(1);
        assertThat(summary.mixedGcCount()).isEqualTo(1);
        assertThat(summary.fullGcCount()).isZero();
        assertThat(summary.remarkCleanupPauseCount()).isEqualTo(2);
        assertThat(summary.humongousTriggerGcIds()).isEqualTo(1);
        assertThat(summary.evacuationFailureGcIds()).isEqualTo(1);
        assertThat(summary.totalGcPauseMs()).isEqualTo(25.8d);
        assertThat(summary.maxGcPauseMs()).isEqualTo(14.8d);
        assertThat(summary.maxPreGcHeapMb()).isEqualTo(280.0d);
        assertThat(summary.lastPostGcHeapMb()).isEqualTo(64.0d);
        assertThat(summary.safepointCount()).isEqualTo(1);
        assertThat(summary.safepointTotalMs()).isEqualTo(15.0d);
    }

    private void writeSampleCorpus(Path root, int fileCount) throws Exception {
        Path pkgDir = root.resolve("src/main/java/com/sample/bench");
        Files.createDirectories(pkgDir);
        for (int i = 0; i < fileCount; i++) {
            String content = """
                    package com.sample.bench;

                    import java.util.List;

                    public class SampleService%d {
                        public String execute(String input) {
                            return helper(input) + "%d";
                        }

                        private String helper(String v) {
                            return v == null ? "" : v.trim();
                        }

                        public int compute(int a, int b) {
                            return a + b + %d;
                        }
                    }
                    """.formatted(i, i, i);
            Files.writeString(pkgDir.resolve("SampleService" + i + ".java"), content, StandardCharsets.UTF_8);
        }
    }
}

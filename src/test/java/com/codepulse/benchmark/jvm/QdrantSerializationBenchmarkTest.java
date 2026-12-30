package com.codepulse.benchmark.jvm;

import com.codepulse.service.vector.CodeVectorPoint;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2C P0 Qdrant 序列化基准框架轻量自动化校验测试。
 * <p>
 * 默认随 {@code mvn -o test -Dspring.config.name=codepulse-offline-test} 运行，
 * 快速校验确定性 1024 维非零向量准备、64/32/16 批大小下新旧 {@code RequestBody} 逐点语义与请求数等价、
 * 有界 Okio 计数消费端排空与不关闭约束、A-F 打散次序计划完整性以及独立产物目录隔离。
 */
class QdrantSerializationBenchmarkTest {

    @Test
    void shouldVerifyPointByPointEquivalenceAndBoundedSinkAcrossBatchSizes(@TempDir Path corpusDir) throws Exception {
        writeSampleCorpus(corpusDir, 25);
        List<CodeVectorPoint> points = QdrantSerializationBenchSupport.prepareVectorPoints(
                corpusDir, 2000, 100L, "benchmark/p0-unit", "sha-p0-unit");

        assertThat(points.size()).isGreaterThan(64);
        ObjectMapper mapper = new ObjectMapper();

        for (int batchSize : List.of(64, 32, 16)) {
            QdrantSerializationBenchSupport.EquivalenceReport eq =
                    QdrantSerializationBenchSupport.verifyPointByPointEquivalence("UNIT_SAMPLE", mapper, points, batchSize);
            int expectedReqs = (points.size() + batchSize - 1) / batchSize;
            assertThat(eq.legacyRequests()).isEqualTo(expectedReqs);
            assertThat(eq.streamingRequests()).isEqualTo(expectedReqs);
            assertThat(eq.verifiedPoints()).isEqualTo(points.size());
            assertThat(eq.verifiedFloatRawBits()).isEqualTo((long) points.size() * BenchmarkPipelineHarness.VECTOR_DIM);
            assertThat(eq.byteExactBatches()).isEqualTo(expectedReqs);
            assertThat(eq.streamingTotalBytes()).isEqualTo(eq.legacyTotalBytes());

            QdrantSerializationBenchSupport.BatchPassMetrics legacyPass =
                    QdrantSerializationBenchSupport.executeBatchSerializationPass(
                            QdrantSerializationBenchSupport.SerializationMode.LEGACY_STRING, batchSize, mapper, points);
            QdrantSerializationBenchSupport.BatchPassMetrics streamPass =
                    QdrantSerializationBenchSupport.executeBatchSerializationPass(
                            QdrantSerializationBenchSupport.SerializationMode.STREAMING, batchSize, mapper, points);

            assertThat(streamPass.requestCount()).isEqualTo(expectedReqs);
            assertThat(legacyPass.requestCount()).isEqualTo(expectedReqs);
            assertThat(streamPass.totalBytes()).isEqualTo(legacyPass.totalBytes());
            assertThat(streamPass.maxBatchBytes()).isEqualTo(legacyPass.maxBatchBytes());
            assertThat(streamPass.minBatchBytes()).isEqualTo(legacyPass.minBatchBytes());
        }
    }

    @Test
    void shouldMatchIndependentLegacyBaselineOnSplitAndIntactSurrogateTruncation() throws Exception {
        float[] vec = BenchmarkPipelineHarness.deterministicVectorFromText("surrogate-bench-test");
        List<CodeVectorPoint> edgePoints = List.of(
                new CodeVectorPoint("id-split", vec, 1L, "o/r", "sha", "A.java", "java",
                        "CLASS", "A", "A", "class A", List.of(), List.of(), 1, 2,
                        "A".repeat(7999) + "🚀" + "tail"),
                new CodeVectorPoint("id-intact", vec, 1L, "o/r", "sha", "B.java", "java",
                        "CLASS", "B", "B", "class B", List.of(), List.of(), 1, 2,
                        "A".repeat(7998) + "🚀" + "tail")
        );
        QdrantSerializationBenchSupport.EquivalenceReport rep =
                QdrantSerializationBenchSupport.verifyPointByPointEquivalence(
                        "UNIT_SURROGATE", new ObjectMapper(), edgePoints, 64);
        assertThat(rep.verifiedPoints()).isEqualTo(2);
        assertThat(rep.verifiedFloatRawBits()).isEqualTo(2L * BenchmarkPipelineHarness.VECTOR_DIM);
    }

    @Test
    void shouldBuildInterleavedPlanCoveringAllGroupsDiagnosticsAndE2eWithIsolatedOutputDir() {
        assertThat(QdrantSerializationBenchmarkOrchestratorMain.OUTPUT_DIR_RELATIVE)
                .isEqualTo("target/jvm-serialization");

        List<QdrantSerializationBenchmarkOrchestratorMain.ForkUnitPlan> plans =
                QdrantSerializationBenchmarkOrchestratorMain.buildExecutionPlan();

        // 18 (MyBatis A-F × 3) + 18 (Synth-L A-F × 3) + 2 (JFR A64/D64) + 6 (E2E A64/D64 × 3) = 44
        assertThat(plans).hasSize(44);

        List<QdrantSerializationBenchmarkOrchestratorMain.ForkUnitPlan> stagePlans = plans.stream()
                .filter(p -> "STAGE_SERIALIZATION".equals(p.unitKind()))
                .toList();
        assertThat(stagePlans).hasSize(36);

        // 验证每组 A-F 在两套语料上均恰好 3 个独立 fork，且同一语料连续两单元不重复同组（打散次序）
        for (String workload : List.of("MYBATIS_3064", "SYNTH_L_10002")) {
            List<QdrantSerializationBenchmarkOrchestratorMain.ForkUnitPlan> wlPlans = stagePlans.stream()
                    .filter(p -> workload.equals(p.workloadId()))
                    .toList();
            assertThat(wlPlans).hasSize(18);
            for (String g : List.of("A", "B", "C", "D", "E", "F")) {
                long count = wlPlans.stream().filter(p -> g.equals(p.groupId())).count();
                assertThat(count).as("workload=%s group=%s forks", workload, g).isEqualTo(3);
            }
            for (int i = 1; i < wlPlans.size(); i++) {
                assertThat(wlPlans.get(i).groupId()).isNotEqualTo(wlPlans.get(i - 1).groupId());
            }
        }

        // 验证独立 JFR 诊断与端到端对照单元均存在且 unitId 唯一
        Set<String> uniqueIds = plans.stream()
                .map(QdrantSerializationBenchmarkOrchestratorMain.ForkUnitPlan::unitId)
                .collect(Collectors.toSet());
        assertThat(uniqueIds).hasSize(plans.size());
        assertThat(plans.stream().filter(QdrantSerializationBenchmarkOrchestratorMain.ForkUnitPlan::diagnosticMode).count())
                .isEqualTo(2);
        assertThat(plans.stream().filter(p -> "E2E_PIPELINE".equals(p.unitKind())).count())
                .isEqualTo(6);
    }

    private void writeSampleCorpus(Path root, int fileCount) throws Exception {
        Path pkgDir = root.resolve("src/main/java/com/sample/p0");
        Files.createDirectories(pkgDir);
        for (int i = 0; i < fileCount; i++) {
            String content = """
                    package com.sample.p0;

                    public class BenchSample%d {
                        /** 中文注释用于验证 UTF-8 序列化等价性 */
                        public String format(String in) {
                            return "前缀-" + in + "-%d";
                        }

                        public int add(int x, int y) {
                            return x + y + %d;
                        }
                    }
                    """.formatted(i, i, i);
            Files.writeString(pkgDir.resolve("BenchSample" + i + ".java"), content, StandardCharsets.UTF_8);
        }
    }
}

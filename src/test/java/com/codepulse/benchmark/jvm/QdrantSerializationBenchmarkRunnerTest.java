package com.codepulse.benchmark.jvm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Path;
import java.util.Set;

/**
 * 2C P0 Qdrant 向量写入序列化专项对照基准显式触发入口。
 * <p>
 * 默认随普通 {@code mvn -o test -Dspring.config.name=codepulse-offline-test} 自动跳过；
 * 仅在显式传入 {@code -Dcodepulse.jvm.serialization.run=true} 时启动 A-F 对照、独立 JFR 诊断与端到端对照套件，
 * 全部产物落盘至 {@code target/jvm-serialization/}，支持断点续跑与按单元重跑。
 */
@EnabledIfSystemProperty(named = "codepulse.jvm.serialization.run", matches = "true")
class QdrantSerializationBenchmarkRunnerTest {

    @Test
    void runQdrantSerializationBenchmarkSuite() throws Exception {
        boolean force = Boolean.parseBoolean(System.getProperty("codepulse.jvm.serialization.force", "false"));
        boolean summarizeOnly = Boolean.parseBoolean(System.getProperty("codepulse.jvm.serialization.summarizeOnly", "false"));
        String unitsRaw = System.getProperty("codepulse.jvm.serialization.units", "").trim();
        Set<String> onlyUnits = unitsRaw.isBlank() ? Set.of() : Set.of(unitsRaw.split(","));

        Path projectRoot = Path.of("").toAbsolutePath().normalize();
        QdrantSerializationBenchmarkOrchestratorMain.runSuite(projectRoot, force, summarizeOnly, onlyUnits);
    }
}

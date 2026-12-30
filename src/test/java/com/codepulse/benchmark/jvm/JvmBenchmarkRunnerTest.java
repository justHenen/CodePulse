package com.codepulse.benchmark.jvm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Path;
import java.util.Set;

/**
 * 2B JVM 全量性能基线实测显式触发入口。
 * <p>
 * 默认随普通 {@code mvn -o test -Dspring.config.name=codepulse-offline-test} 自动跳过；
 * 仅在显式传入 {@code -Dcodepulse.jvm.benchmark.run=true} 时启动独立 JDK 21 JVM fork 套件。
 */
@EnabledIfSystemProperty(named = "codepulse.jvm.benchmark.run", matches = "true")
class JvmBenchmarkRunnerTest {

    @Test
    void runFullJvmBenchmarkSuite() throws Exception {
        boolean force = Boolean.parseBoolean(System.getProperty("codepulse.jvm.benchmark.force", "false"));
        boolean summarizeOnly = Boolean.parseBoolean(System.getProperty("codepulse.jvm.benchmark.summarizeOnly", "false"));
        String unitsRaw = System.getProperty("codepulse.jvm.benchmark.units", "").trim();
        Set<String> onlyUnits = unitsRaw.isBlank() ? Set.of() : Set.of(unitsRaw.split(","));

        Path projectRoot = Path.of("").toAbsolutePath().normalize();
        JvmBenchmarkOrchestratorMain.runSuite(projectRoot, force, summarizeOnly, onlyUnits);
    }
}

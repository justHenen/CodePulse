package com.codepulse.service.parser;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.enums.SymbolType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * JavaParser 深度 AST 解析器、多语言结构化切分器与仓库安全遍历单元测试。
 */
class AstAndGenericParserTest {

    private final JavaAstCodeParser javaParser = new JavaAstCodeParser();
    private final GenericCodeSplitter genericSplitter = new GenericCodeSplitter();

    @Test
    void shouldExtractJava21ClassesRecordsAnnotationsLinesAndCalledSymbols() {
        String javaSource = """
                package com.example.order;

                import org.springframework.stereotype.Service;
                import org.springframework.transaction.annotation.Transactional;

                /**
                 * 订单领域核心服务。
                 */
                @Service
                public class OrderService {

                    private final OrderMapper orderMapper;

                    public OrderService(OrderMapper orderMapper) {
                        this.orderMapper = orderMapper;
                    }

                    /**
                     * 创建订单并扣减库存。
                     */
                    @Transactional(rollbackFor = Exception.class)
                    public OrderSummary createOrder(String userId, int quantity) {
                        validateInput(userId, quantity);
                        orderMapper.insertOrder(userId, quantity);
                        return new OrderSummary(userId, quantity);
                    }

                    private void validateInput(String userId, int quantity) {
                        if (quantity <= 0) {
                            throw new IllegalArgumentException("bad qty");
                        }
                    }

                    public record OrderSummary(String userId, int quantity) {
                    }
                }
                """;

        Optional<List<ParsedCodeChunk>> parsedOpt = javaParser.parse("src/main/java/com/example/order/OrderService.java", javaSource);
        assertThat(parsedOpt).isPresent();
        List<ParsedCodeChunk> chunks = parsedOpt.get();

        // 包含：OrderService(CLASS)、构造器(CONSTRUCTOR)、createOrder(METHOD)、validateInput(METHOD)、OrderSummary(RECORD)
        assertThat(chunks).extracting(ParsedCodeChunk::symbolType)
                .contains(SymbolType.CLASS, SymbolType.CONSTRUCTOR, SymbolType.METHOD, SymbolType.RECORD);

        ParsedCodeChunk classChunk = chunks.stream()
                .filter(c -> c.symbolType() == SymbolType.CLASS && "OrderService".equals(c.symbolName()))
                .findFirst()
                .orElseThrow();
        assertThat(classChunk.qualifiedName()).isEqualTo("com.example.order.OrderService");
        assertThat(classChunk.annotations()).contains("@Service");
        assertThat(classChunk.startLine()).isEqualTo(6);

        ParsedCodeChunk createMethod = chunks.stream()
                .filter(c -> c.symbolType() == SymbolType.METHOD && "createOrder".equals(c.symbolName()))
                .findFirst()
                .orElseThrow();
        assertThat(createMethod.qualifiedName()).isEqualTo("com.example.order.OrderService#createOrder(String,int)");
        assertThat(createMethod.annotations()).anyMatch(a -> a.startsWith("@Transactional"));
        assertThat(createMethod.calledSymbols()).contains("validateInput", "orderMapper.insertOrder");
        // 起始行应包含方法上方 Javadoc（第 18 行），结束行为方法闭合花括号（第 26 行）
        assertThat(createMethod.startLine()).isEqualTo(18);
        assertThat(createMethod.endLine()).isEqualTo(26);
        assertThat(createMethod.content()).contains("创建订单并扣减库存").contains("orderMapper.insertOrder");

        ParsedCodeChunk recordChunk = chunks.stream()
                .filter(c -> c.symbolType() == SymbolType.RECORD && "OrderSummary".equals(c.symbolName()))
                .findFirst()
                .orElseThrow();
        assertThat(recordChunk.qualifiedName()).isEqualTo("com.example.order.OrderService.OrderSummary");
    }

    @Test
    void shouldFallbackToGenericSplitterWhenJavaSyntaxIsBroken() {
        String brokenJava = "public class Broken { void test( { missing brace";
        assertThat(javaParser.parse("Broken.java", brokenJava)).isEmpty();

        RepositoryCodeParser repoParser = new RepositoryCodeParser(new CodePulseProperties(), javaParser, genericSplitter);
        List<ParsedCodeChunk> fallback = repoParser.parseSingleFile("Broken.java", "java", brokenJava);
        assertThat(fallback).hasSize(1);
        assertThat(fallback.get(0).symbolType()).isEqualTo(SymbolType.CHUNK);
        assertThat(fallback.get(0).startLine()).isEqualTo(1);
    }

    @Test
    void shouldSplitPythonGoTypeScriptAndMarkdownWithAccurateLineNumbers() {
        String py = """
                import os

                @app.route("/health")
                def health_check():
                    return "ok"

                class Analyzer:
                    def run(self):
                        return True
                """;
        List<ParsedCodeChunk> pyChunks = genericSplitter.split("app/main.py", "python", py);
        assertThat(pyChunks).anyMatch(c -> c.symbolType() == SymbolType.METHOD
                && "health_check".equals(c.symbolName())
                && c.annotations().contains("@app.route(\"/health\")")
                && c.startLine() == 3);
        assertThat(pyChunks).anyMatch(c -> c.symbolType() == SymbolType.CLASS && "Analyzer".equals(c.symbolName()));

        String md = """
                # Overview
                Intro line.
                ```bash
                # not a markdown heading
                echo hi
                ```

                ## Architecture
                Details here.
                """;
        List<ParsedCodeChunk> mdChunks = genericSplitter.split("README.md", "markdown", md);
        assertThat(mdChunks).extracting(ParsedCodeChunk::symbolName)
                .containsExactly("Overview", "Architecture");
        assertThat(mdChunks.get(1).startLine()).isEqualTo(8);
    }

    @Test
    void shouldSkipIgnoredDirectoriesAndBinaryFilesDuringRepositoryWalk(@TempDir Path tempDir) throws Exception {
        Files.createDirectories(tempDir.resolve("src/main/java/demo"));
        Files.writeString(tempDir.resolve("src/main/java/demo/Hello.java"), """
                package demo;
                public class Hello {
                    public String greet() { return "hi"; }
                }
                """);
        Files.writeString(tempDir.resolve("application.yml"), "server:\n  port: 8080\n");

        // 应被跳过的构建产物目录、node_modules 及含 NUL 字节的二进制文件
        Files.createDirectories(tempDir.resolve("node_modules/pkg"));
        Files.writeString(tempDir.resolve("node_modules/pkg/index.js"), "export function ignored() {}");
        Files.createDirectories(tempDir.resolve("target/classes"));
        Files.writeString(tempDir.resolve("target/classes/Ignored.java"), "class Ignored {}");
        Files.write(tempDir.resolve("binary.yml"), new byte[]{0x00, 0x01, 0x02, 0x03});

        RepositoryCodeParser repoParser = new RepositoryCodeParser(new CodePulseProperties(), javaParser, genericSplitter);
        RepositoryCodeParser.RepoParseResult result = repoParser.parseRepository(tempDir);

        assertThat(result.includedFiles()).hasSize(2);
        assertThat(result.languageFileStats()).containsEntry("java", 1).containsEntry("yaml", 1);
        assertThat(result.chunks()).noneMatch(c -> c.filePath().contains("node_modules") || c.filePath().contains("target"));
    }
}

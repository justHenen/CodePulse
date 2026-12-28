package com.codepulse.service.parser;

import com.codepulse.config.CodePulseProperties;
import com.codepulse.util.PathSafetyUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 仓库源码安全遍历与 AST / 多语言切片总控服务。
 * <p>
 * 遍历期间严格阻断符号链接与路径穿越，自动过滤构建产物与二进制大文件，
 * 对 {@code .java} 文件优先交由 {@link JavaAstCodeParser} 执行深度语法树解析，
 * 其余受支持语言及解析异常文件由 {@link GenericCodeSplitter} 执行结构化兜底切分。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RepositoryCodeParser {

    /**
     * 遍历时跳过的常见版本控制、依赖缓存与构建输出目录。
     */
    private static final Set<String> IGNORED_DIRS = Set.of(
            ".git", "node_modules", "target", "build", "dist", "out",
            ".gradle", ".idea", ".vscode", ".mvn", "vendor",
            "__pycache__", ".venv", "venv", "bin", "obj", "coverage",
            ".next", ".nuxt", ".cache"
    );

    /**
     * 扩展名到语言标识的映射表。
     */
    private static final Map<String, String> EXTENSION_LANGUAGE_MAP = Map.ofEntries(
            Map.entry(".java", "java"),
            Map.entry(".py", "python"),
            Map.entry(".go", "go"),
            Map.entry(".ts", "typescript"),
            Map.entry(".tsx", "typescript"),
            Map.entry(".js", "javascript"),
            Map.entry(".jsx", "javascript"),
            Map.entry(".mjs", "javascript"),
            Map.entry(".cjs", "javascript"),
            Map.entry(".yml", "yaml"),
            Map.entry(".yaml", "yaml"),
            Map.entry(".md", "markdown"),
            Map.entry(".markdown", "markdown"),
            Map.entry(".sql", "sql"),
            Map.entry(".xml", "xml"),
            Map.entry(".json", "json"),
            Map.entry(".properties", "config"),
            Map.entry(".toml", "config"),
            Map.entry(".conf", "config"),
            Map.entry(".sh", "shell"),
            Map.entry(".dockerfile", "docker")
    );

    /**
     * 特殊无扩展名源码/构建文件名映射。
     */
    private static final Map<String, String> SPECIAL_FILENAME_MAP = Map.of(
            "dockerfile", "docker",
            "makefile", "shell"
    );

    /**
     * 应用配置属性（构造器注入）。
     */
    private final CodePulseProperties properties;

    /**
     * Java 深度 AST 解析器（构造器注入）。
     */
    private final JavaAstCodeParser javaAstCodeParser;

    /**
     * 多语言与兜底通用切分器（构造器注入）。
     */
    private final GenericCodeSplitter genericCodeSplitter;

    /**
     * 安全遍历本地克隆仓库并完成全部受支持源码文件的 AST/结构化切分。
     *
     * @param repoRoot 克隆仓库根目录
     * @return 解析汇总结果（包含已安全收录的文件清单、全部切片与各语言文件分布）
     */
    public RepoParseResult parseRepository(Path repoRoot) {
        int maxFiles = Math.max(10, properties.getGithub().getMaxFiles());
        long maxFileSize = Math.max(4096L, properties.getGithub().getMaxFileSizeBytes());

        List<Path> includedFiles = new ArrayList<>();
        List<ParsedCodeChunk> chunks = new ArrayList<>();
        Map<String, Integer> languageFileStats = new LinkedHashMap<>();

        try {
            Files.walkFileTree(repoRoot, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(repoRoot)) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (Files.isSymbolicLink(dir)) {
                        log.warn("跳过符号链接目录以防路径逃逸: {}", dir);
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    String dirName = dir.getFileName().toString();
                    if (IGNORED_DIRS.contains(dirName)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (includedFiles.size() >= maxFiles) {
                        log.warn("仓库扫描文件数达到上限 {}，终止继续遍历: root={}", maxFiles, repoRoot);
                        return FileVisitResult.TERMINATE;
                    }
                    if (!PathSafetyUtils.isSafeRegularFileInsideRoot(repoRoot, file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (attrs.size() <= 0 || attrs.size() > maxFileSize) {
                        return FileVisitResult.CONTINUE;
                    }

                    String relativePath = PathSafetyUtils.toPosixRelativePath(repoRoot, file);
                    String language = detectLanguage(file.getFileName().toString());
                    if (language == null) {
                        return FileVisitResult.CONTINUE;
                    }

                    byte[] bytes;
                    try {
                        bytes = Files.readAllBytes(file);
                    } catch (IOException ex) {
                        log.warn("读取源码文件失败，已跳过: file={}, reason={}", relativePath, ex.getMessage());
                        return FileVisitResult.CONTINUE;
                    }
                    if (looksBinary(bytes)) {
                        return FileVisitResult.CONTINUE;
                    }

                    String sourceCode = new String(bytes, StandardCharsets.UTF_8);
                    List<ParsedCodeChunk> fileChunks = parseSingleFile(relativePath, language, sourceCode);
                    if (!fileChunks.isEmpty()) {
                        includedFiles.add(file);
                        chunks.addAll(fileChunks);
                        languageFileStats.merge(language, 1, Integer::sum);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ex) {
            log.error("遍历克隆仓库目录失败: root={}", repoRoot, ex);
            throw new IllegalStateException("遍历仓库源码目录失败: " + ex.getMessage(), ex);
        }

        return new RepoParseResult(includedFiles, chunks, languageFileStats);
    }

    /**
     * 对单个已读取源码文件执行语言路由解析。
     *
     * @param relativePath 相对路径
     * @param language     语言标识
     * @param sourceCode   源码文本
     * @return 解析切片列表
     */
    public List<ParsedCodeChunk> parseSingleFile(String relativePath, String language, String sourceCode) {
        if ("java".equals(language)) {
            Optional<List<ParsedCodeChunk>> astChunks = javaAstCodeParser.parse(relativePath, sourceCode);
            if (astChunks.isPresent()) {
                return astChunks.get();
            }
        }
        return genericCodeSplitter.split(relativePath, language, sourceCode);
    }

    /**
     * 按文件名与扩展名识别源码语言类型。
     *
     * @param fileName 文件名
     * @return 语言标识；不支持的二进制或杂项文件返回 {@code null}
     */
    public String detectLanguage(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return null;
        }
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".min.js") || lower.endsWith(".min.css")
                || lower.equals("package-lock.json") || lower.equals("yarn.lock")
                || lower.equals("pnpm-lock.yaml")) {
            return null;
        }
        String special = SPECIAL_FILENAME_MAP.get(lower);
        if (special != null) {
            return special;
        }
        int dot = lower.lastIndexOf('.');
        if (dot < 0) {
            return null;
        }
        return EXTENSION_LANGUAGE_MAP.get(lower.substring(dot));
    }

    private boolean looksBinary(byte[] bytes) {
        int probeLen = Math.min(bytes.length, 4096);
        for (int i = 0; i < probeLen; i++) {
            if (bytes[i] == 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 仓库源码解析汇总结果。
     *
     * @param includedFiles     纳入索引与快照归档的安全源码文件绝对路径列表
     * @param chunks            全部 AST 与通用切分产出的代码符号切片
     * @param languageFileStats 各语言已索引文件数量分布
     */
    public record RepoParseResult(
            List<Path> includedFiles,
            List<ParsedCodeChunk> chunks,
            Map<String, Integer> languageFileStats
    ) {
    }
}

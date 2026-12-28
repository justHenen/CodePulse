package com.codepulse.service.eval;

import com.codepulse.entity.CodeSymbol;
import com.codepulse.entity.RepoProject;
import com.codepulse.mapper.CodeSymbolMapper;
import com.codepulse.mapper.RepoProjectMapper;
import com.codepulse.service.parser.GenericCodeSplitter;
import com.codepulse.service.parser.JavaAstCodeParser;
import com.codepulse.service.parser.ParsedCodeChunk;
import com.codepulse.service.qa.SourceSnippetService;
import com.codepulse.service.review.PrReviewToolExecutor;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.TreeWalk;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 评测专用内存基线索引（无需 MySQL / Qdrant）。
 * <p>
 * 使用 JGit 直接从本地浅克隆仓库（{@code work/eval/<repoName>}）读取 {@code baseCommitSha} 对应的只读 Git 树，
 * 通过生产级 {@link JavaAstCodeParser} 与 {@link GenericCodeSplitter} 构建内存 {@link CodeSymbol} 集合，
 * 并通过 JDK 动态代理向真实 {@link PrReviewToolExecutor} 与 {@link SourceSnippetService} 提供与生产
 * {@link CodeSymbolMapper} SQL 完全一致的查询语义（含大小写不敏感 LIKE 子串匹配、排序与条数上限）。
 * <p>
 * 索引基线时主动跳过 {@code src/test/} 与文档/日志目录，防止反向构造的修复提交中包含的新增回归测试造成答案泄漏。
 */
public class InMemoryRepoIndex {

    private static final long MAX_FILE_SIZE_BYTES = 512L * 1024L;
    private static final int MAX_INDEXED_FILES = 3_000;

    private static final Set<String> IGNORED_PATH_SEGMENTS = Set.of(
            ".git", ".github", "node_modules", "target", "build", "dist", "out", ".gradle", ".mvn", "docs"
    );

    private static final Map<String, String> EXTENSION_LANGUAGE_MAP = Map.of(
            ".java", "java",
            ".yml", "yaml",
            ".yaml", "yaml",
            ".sql", "sql",
            ".properties", "config"
    );

    private final List<CodeSymbol> symbols = new ArrayList<>();
    private final Map<Long, RepoProject> repos = new HashMap<>();
    private long nextSymbolId = 1L;

    /**
     * 注册仓库元数据（供 {@link SourceSnippetService} 通过 {@code RepoProjectMapper.selectById} 查询）。
     *
     * @param repoProject 仓库元数据
     */
    public void registerRepo(RepoProject repoProject) {
        repos.put(repoProject.getId(), repoProject);
    }

    /**
     * 直接向内存表写入符号切片（供离线单元测试使用）。
     *
     * @param symbol 代码符号记录
     */
    public void addSymbol(CodeSymbol symbol) {
        if (symbol.getId() == null) {
            symbol.setId(nextSymbolId++);
        } else {
            nextSymbolId = Math.max(nextSymbolId, symbol.getId() + 1);
        }
        symbols.add(symbol);
    }

    /**
     * 使用 JGit 从本地克隆仓库的指定 {@code baseCommitSha} 读取生产源码并建立内存 AST 符号索引。
     * <p>
     * 不会修改本地工作区 HEAD 或检出状态，安全支持同一仓库多个不同历史提交的并行/连续评测。
     *
     * @param repoDir      本地浅克隆仓库根目录（如 {@code work/eval/resilience4j}）
     * @param repoId       分配给本次基线的仓库 ID
     * @param repoKey      仓库标识（{@code owner/repo}）
     * @param commitSha    待索引的基线 Commit SHA
     * @param javaParser   生产 {@link JavaAstCodeParser}
     * @param splitter     生产 {@link GenericCodeSplitter}
     * @param objectMapper JSON 序列化器
     * @return 本次入库的符号切片总数
     */
    public int indexGitCommit(Path repoDir,
                              Long repoId,
                              String repoKey,
                              String commitSha,
                              JavaAstCodeParser javaParser,
                              GenericCodeSplitter splitter,
                              ObjectMapper objectMapper) {
        Path gitDir = repoDir.resolve(".git");
        if (!Files.exists(gitDir)) {
            throw new IllegalStateException("本地评测仓库不存在，请先在 work/eval 下准备克隆: " + repoDir.toAbsolutePath());
        }

        registerRepo(RepoProject.builder()
                .id(repoId)
                .repoKey(repoKey)
                .repoUrl("https://github.com/" + repoKey)
                .activeCommitSha(commitSha)
                .status("READY")
                .build());

        int indexedFiles = 0;
        int addedSymbols = 0;

        try (Repository repository = new FileRepositoryBuilder()
                .setGitDir(gitDir.toFile())
                .readEnvironment()
                .findGitDir()
                .build();
             RevWalk revWalk = new RevWalk(repository)) {

            ObjectId commitId = repository.resolve(commitSha);
            if (commitId == null) {
                throw new IllegalStateException("本地仓库 " + repoKey + " 中未找到基线提交: " + commitSha);
            }
            RevCommit commit = revWalk.parseCommit(commitId);

            try (TreeWalk treeWalk = new TreeWalk(repository)) {
                treeWalk.addTree(commit.getTree());
                treeWalk.setRecursive(true);

                while (treeWalk.next() && indexedFiles < MAX_INDEXED_FILES) {
                    String path = treeWalk.getPathString().replace('\\', '/');
                    if (shouldSkipPath(path)) {
                        continue;
                    }
                    String language = detectLanguage(path);
                    if (language == null) {
                        continue;
                    }

                    ObjectLoader loader = repository.open(treeWalk.getObjectId(0));
                    if (loader.getSize() <= 0 || loader.getSize() > MAX_FILE_SIZE_BYTES) {
                        continue;
                    }
                    byte[] bytes = loader.getBytes();
                    if (looksBinary(bytes)) {
                        continue;
                    }

                    String sourceCode = new String(bytes, StandardCharsets.UTF_8);
                    List<ParsedCodeChunk> chunks = parseFile(path, language, sourceCode, javaParser, splitter);
                    if (chunks.isEmpty()) {
                        continue;
                    }
                    indexedFiles++;
                    for (ParsedCodeChunk chunk : chunks) {
                        addSymbol(toCodeSymbol(repoId, commitSha, chunk, objectMapper));
                        addedSymbols++;
                    }
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("索引本地评测仓库基线提交失败: repo=" + repoKey + ", commit=" + commitSha, ex);
        }
        return addedSymbols;
    }

    /**
     * 对齐生产 {@link CodeSymbolMapper#selectCallerSymbols} SQL 语义：
     * <ul>
     *     <li>强制 {@code repo_id = repoId AND commit_sha = commitSha}；</li>
     *     <li>过滤 {@code called_symbols} 非空且不为 {@code "[]"}；</li>
     *     <li>任意目标符号满足大小写不敏感子串匹配（等价于 MySQL 默认 collation 下的 {@code LIKE CONCAT('%', sym, '%')}）；</li>
     *     <li>按 {@code id ASC} 排序并截断至 {@code limit} 条。</li>
     * </ul>
     */
    public List<CodeSymbol> selectCallerSymbols(Long repoId,
                                                String commitSha,
                                                List<String> targetSymbols,
                                                int limit) {
        if (repoId == null || commitSha == null || targetSymbols == null || targetSymbols.isEmpty() || limit <= 0) {
            return List.of();
        }
        List<String> lowerTargets = targetSymbols.stream()
                .filter(Objects::nonNull)
                .map(s -> s.toLowerCase(Locale.ROOT))
                .toList();
        return symbols.stream()
                .filter(s -> Objects.equals(repoId, s.getRepoId()) && Objects.equals(commitSha, s.getCommitSha()))
                .filter(s -> s.getCalledSymbols() != null
                        && !s.getCalledSymbols().isEmpty()
                        && !"[]".equals(s.getCalledSymbols()))
                .filter(s -> {
                    String lowerCalled = s.getCalledSymbols().toLowerCase(Locale.ROOT);
                    for (String target : lowerTargets) {
                        if (lowerCalled.contains(target)) {
                            return true;
                        }
                    }
                    return false;
                })
                .sorted(Comparator.comparing(CodeSymbol::getId, Comparator.nullsLast(Comparator.naturalOrder())))
                .limit(limit)
                .toList();
    }

    /**
     * 对齐生产 {@link CodeSymbolMapper#selectCalleeSymbols} SQL 语义：
     * <ul>
     *     <li>强制 {@code repo_id = repoId AND commit_sha = commitSha}；</li>
     *     <li>{@code symbol_name IN (...)} 大小写不敏感精确匹配（MySQL 默认 collation）；</li>
     *     <li>按 {@code file_path ASC, start_line ASC} 排序并截断至 {@code limit} 条。</li>
     * </ul>
     */
    public List<CodeSymbol> selectCalleeSymbols(Long repoId,
                                                String commitSha,
                                                List<String> calleeNames,
                                                int limit) {
        if (repoId == null || commitSha == null || calleeNames == null || calleeNames.isEmpty() || limit <= 0) {
            return List.of();
        }
        Set<String> lowerNames = calleeNames.stream()
                .filter(Objects::nonNull)
                .map(s -> s.toLowerCase(Locale.ROOT))
                .collect(java.util.stream.Collectors.toSet());
        return symbols.stream()
                .filter(s -> Objects.equals(repoId, s.getRepoId()) && Objects.equals(commitSha, s.getCommitSha()))
                .filter(s -> s.getSymbolName() != null && lowerNames.contains(s.getSymbolName().toLowerCase(Locale.ROOT)))
                .sorted(Comparator
                        .comparing(CodeSymbol::getFilePath, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(CodeSymbol::getStartLine, Comparator.nullsLast(Comparator.naturalOrder())))
                .limit(limit)
                .toList();
    }

    /**
     * 对齐生产 {@link CodeSymbolMapper#selectRelatedConfigSymbols} SQL 语义：
     * <ul>
     *     <li>强制 {@code repo_id = repoId AND commit_sha = commitSha}；</li>
     *     <li>匹配 {@code language IN ('yaml', 'sql')} 或 {@code file_path LIKE '%Config%'} / {@code '%Interceptor%'}
     *         或 {@code annotations LIKE '%Configuration%'} / {@code '%EnableAsync%'}；</li>
     *     <li>按 {@code file_path ASC, start_line ASC} 排序并截断至 {@code limit} 条。</li>
     * </ul>
     */
    public List<CodeSymbol> selectRelatedConfigSymbols(Long repoId, String commitSha, int limit) {
        if (repoId == null || commitSha == null || limit <= 0) {
            return List.of();
        }
        return symbols.stream()
                .filter(s -> Objects.equals(repoId, s.getRepoId()) && Objects.equals(commitSha, s.getCommitSha()))
                .filter(s -> isRelatedConfig(s))
                .sorted(Comparator
                        .comparing(CodeSymbol::getFilePath, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(CodeSymbol::getStartLine, Comparator.nullsLast(Comparator.naturalOrder())))
                .limit(limit)
                .toList();
    }

    /**
     * 对齐生产 {@link CodeSymbolMapper#selectByRepoCommitAndFilePath} SQL 语义：
     * 按 {@code start_line ASC, end_line DESC, id ASC} 排序。
     */
    public List<CodeSymbol> selectByRepoCommitAndFilePath(Long repoId, String commitSha, String filePath) {
        if (repoId == null || commitSha == null || filePath == null) {
            return List.of();
        }
        return symbols.stream()
                .filter(s -> Objects.equals(repoId, s.getRepoId())
                        && Objects.equals(commitSha, s.getCommitSha())
                        && Objects.equals(filePath, s.getFilePath()))
                .sorted(Comparator
                        .comparing(CodeSymbol::getStartLine, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(CodeSymbol::getEndLine, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(CodeSymbol::getId, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
    }

    /**
     * 对齐生产 {@link CodeSymbolMapper#selectOverlappingSymbols} SQL 语义。
     */
    public List<CodeSymbol> selectOverlappingSymbols(Long repoId,
                                                     String commitSha,
                                                     String filePath,
                                                     int startLine,
                                                     int endLine) {
        if (repoId == null || commitSha == null || filePath == null) {
            return List.of();
        }
        return symbols.stream()
                .filter(s -> Objects.equals(repoId, s.getRepoId())
                        && Objects.equals(commitSha, s.getCommitSha())
                        && Objects.equals(filePath, s.getFilePath()))
                .filter(s -> s.getStartLine() != null && s.getEndLine() != null
                        && s.getStartLine() <= endLine && s.getEndLine() >= startLine)
                .sorted(Comparator
                        .comparingInt((CodeSymbol s) -> s.getEndLine() - s.getStartLine())
                        .thenComparingInt(CodeSymbol::getStartLine))
                .limit(20)
                .toList();
    }

    /**
     * 对齐生产 {@link CodeSymbolMapper#countByRepoAndCommit} SQL 语义。
     */
    public long countByRepoAndCommit(Long repoId, String commitSha) {
        return symbols.stream()
                .filter(s -> Objects.equals(repoId, s.getRepoId()) && Objects.equals(commitSha, s.getCommitSha()))
                .count();
    }

    /**
     * 创建实现生产 {@link CodeSymbolMapper} 接口的内存代理对象。
     */
    @SuppressWarnings("unchecked")
    public CodeSymbolMapper asCodeSymbolMapper() {
        return (CodeSymbolMapper) Proxy.newProxyInstance(
                CodeSymbolMapper.class.getClassLoader(),
                new Class<?>[]{CodeSymbolMapper.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "selectCallerSymbols" -> selectCallerSymbols(
                            (Long) args[0], (String) args[1], (List<String>) args[2], (Integer) args[3]);
                    case "selectCalleeSymbols" -> selectCalleeSymbols(
                            (Long) args[0], (String) args[1], (List<String>) args[2], (Integer) args[3]);
                    case "selectRelatedConfigSymbols" -> selectRelatedConfigSymbols(
                            (Long) args[0], (String) args[1], (Integer) args[2]);
                    case "selectByRepoCommitAndFilePath" -> selectByRepoCommitAndFilePath(
                            (Long) args[0], (String) args[1], (String) args[2]);
                    case "selectOverlappingSymbols" -> selectOverlappingSymbols(
                            (Long) args[0], (String) args[1], (String) args[2], (Integer) args[3], (Integer) args[4]);
                    case "countByRepoAndCommit" -> countByRepoAndCommit((Long) args[0], (String) args[1]);
                    case "toString" -> "InMemoryCodeSymbolMapper(size=" + symbols.size() + ")";
                    default -> throw new UnsupportedOperationException(
                            "评测内存 CodeSymbolMapper 未实现方法: " + method.getName());
                }
        );
    }

    /**
     * 创建实现生产 {@link RepoProjectMapper} 接口的内存代理对象（供 {@link SourceSnippetService} 使用）。
     */
    public RepoProjectMapper asRepoProjectMapper() {
        return (RepoProjectMapper) Proxy.newProxyInstance(
                RepoProjectMapper.class.getClassLoader(),
                new Class<?>[]{RepoProjectMapper.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "selectById" -> repos.get(args[0]);
                    case "toString" -> "InMemoryRepoProjectMapper(size=" + repos.size() + ")";
                    default -> throw new UnsupportedOperationException(
                            "评测内存 RepoProjectMapper 未实现方法: " + method.getName());
                }
        );
    }

    /**
     * 基于当前内存索引直接装配真实的 {@link PrReviewToolExecutor}（内部使用真实 {@link SourceSnippetService}）。
     *
     * @param objectMapper JSON 序列化器
     * @return 与生产工具语义完全一致的 {@link PrReviewToolExecutor}
     */
    public PrReviewToolExecutor createToolExecutor(ObjectMapper objectMapper) {
        CodeSymbolMapper symbolMapper = asCodeSymbolMapper();
        RepoProjectMapper repoMapper = asRepoProjectMapper();
        SourceSnippetService snippetService = new SourceSnippetService(repoMapper, symbolMapper);
        return new PrReviewToolExecutor(symbolMapper, snippetService, objectMapper);
    }

    private boolean isRelatedConfig(CodeSymbol s) {
        String lang = s.getLanguage() == null ? "" : s.getLanguage().toLowerCase(Locale.ROOT);
        if ("yaml".equals(lang) || "sql".equals(lang)) {
            return true;
        }
        return containsIgnoreCase(s.getFilePath(), "config")
                || containsIgnoreCase(s.getFilePath(), "interceptor")
                || containsIgnoreCase(s.getAnnotations(), "configuration")
                || containsIgnoreCase(s.getAnnotations(), "enableasync");
    }

    private boolean containsIgnoreCase(String text, String lowerNeedle) {
        return text != null && text.toLowerCase(Locale.ROOT).contains(lowerNeedle);
    }

    private boolean shouldSkipPath(String relativePath) {
        String lower = relativePath.toLowerCase(Locale.ROOT);
        // 严禁索引测试代码目录，防止反向修复提交里的新增回归单测泄漏答案
        if (lower.startsWith("src/test/") || lower.contains("/src/test/")) {
            return true;
        }
        String[] segments = relativePath.split("/");
        for (int i = 0; i < segments.length - 1; i++) {
            if (IGNORED_PATH_SEGMENTS.contains(segments[i])) {
                return true;
            }
        }
        return false;
    }

    private String detectLanguage(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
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

    private List<ParsedCodeChunk> parseFile(String path,
                                            String language,
                                            String sourceCode,
                                            JavaAstCodeParser javaParser,
                                            GenericCodeSplitter splitter) {
        if ("java".equals(language)) {
            Optional<List<ParsedCodeChunk>> ast = javaParser.parse(path, sourceCode);
            if (ast.isPresent()) {
                return ast.get();
            }
        }
        return splitter.split(path, language, sourceCode);
    }

    private CodeSymbol toCodeSymbol(Long repoId,
                                    String commitSha,
                                    ParsedCodeChunk chunk,
                                    ObjectMapper objectMapper) {
        String pointId = UUID.nameUUIDFromBytes((repoId + "|" + commitSha + "|" + chunk.filePath()
                + "|" + chunk.startLine() + "|" + chunk.endLine() + "|" + chunk.qualifiedName())
                .getBytes(StandardCharsets.UTF_8)).toString();
        return CodeSymbol.builder()
                .pointId(pointId)
                .repoId(repoId)
                .commitSha(commitSha)
                .filePath(chunk.filePath())
                .language(chunk.language())
                .symbolType(chunk.symbolType().name())
                .symbolName(chunk.symbolName())
                .qualifiedName(chunk.qualifiedName())
                .signature(chunk.signature())
                .annotations(toJsonArray(chunk.annotations(), objectMapper))
                .calledSymbols(toJsonArray(chunk.calledSymbols(), objectMapper))
                .startLine(chunk.startLine())
                .endLine(chunk.endLine())
                .content(chunk.content())
                .build();
    }

    private String toJsonArray(List<String> list, ObjectMapper objectMapper) {
        if (list == null || list.isEmpty()) {
            return "[]";
        }
        try {
            return objectMapper.writeValueAsString(list);
        } catch (Exception ex) {
            return "[]";
        }
    }
}

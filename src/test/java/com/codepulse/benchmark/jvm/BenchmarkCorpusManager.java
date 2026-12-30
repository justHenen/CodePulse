package com.codepulse.benchmark.jvm;

import com.codepulse.service.eval.retrieval.GitTreeSourceLoader;
import com.codepulse.service.parser.GenericCodeSplitter;
import com.codepulse.service.parser.JavaAstCodeParser;
import com.codepulse.service.parser.ParsedCodeChunk;
import com.codepulse.service.parser.RepositoryCodeParser;
import com.codepulse.config.CodePulseProperties;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * JVM 性能实验语料管理器。
 * <p>
 * 负责以只读方式按 {@link GitTreeSourceLoader#loadMainJavaFiles(Path, String)} 范围从本地
 * {@code work/eval/} 仓库的历史 Commit 提取主源码 Java 文件（严禁对源仓执行 {@code git checkout}），
 * 以及基于真实 {@code mybatis-3} 源码确定性扩增合成大语料（L 约 1 万切片、XL 约 3 万切片），
 * 所有生成语料均落盘至 git 忽略的 {@code target/jvm-benchmark/corpora/}，绝不计入单次实验指标。
 */
public final class BenchmarkCorpusManager {

    /**
     * 真实三仓新旧 Commit 语料与合成 L/XL 语料固定规格表。
     */
    public static final String CORPUS_HIKARI_NEW = "hikaricp-afbb9ddb";
    public static final String CORPUS_HIKARI_OLD = "hikaricp-1b2827ed";
    public static final String CORPUS_GSON_NEW = "gson-ecaa5711";
    public static final String CORPUS_GSON_OLD = "gson-03337640";
    public static final String CORPUS_MYBATIS_NEW = "mybatis3-bd58d4b1";
    public static final String CORPUS_MYBATIS_OLD = "mybatis3-a0f2a954";
    public static final String CORPUS_SYNTHETIC_L = "synthetic-L-10k";
    public static final String CORPUS_SYNTHETIC_XL = "synthetic-XL-30k";

    private static final Pattern PACKAGE_LINE_PATTERN = Pattern.compile("(?m)^(\\s*package\\s+)([A-Za-z0-9_.]+)(\\s*;)");
    private static final String READY_MARKER_FILE = ".corpus-ready.txt";

    private final Path projectRoot;
    private final Path evalReposRoot;
    private final Path corporaRoot;

    /**
     * 构造语料管理器。
     *
     * @param projectRoot 项目根目录
     */
    public BenchmarkCorpusManager(Path projectRoot) {
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
        this.evalReposRoot = this.projectRoot.resolve("work").resolve("eval");
        this.corporaRoot = this.projectRoot.resolve("target").resolve("jvm-benchmark").resolve("corpora");
    }

    /**
     * 返回全部标准语料规格映射表。
     *
     * @return 有序语料规格表
     */
    public static Map<String, BenchmarkModels.CorpusSpec> standardSpecs() {
        Map<String, BenchmarkModels.CorpusSpec> specs = new LinkedHashMap<>();
        specs.put(CORPUS_HIKARI_NEW, new BenchmarkModels.CorpusSpec(
                CORPUS_HIKARI_NEW, "HikariCP (afbb9ddb)", "HikariCP", "afbb9ddb", false, 0, 2000));
        specs.put(CORPUS_HIKARI_OLD, new BenchmarkModels.CorpusSpec(
                CORPUS_HIKARI_OLD, "HikariCP Old (1b2827ed)", "HikariCP", "1b2827ed", false, 0, 2000));
        specs.put(CORPUS_GSON_NEW, new BenchmarkModels.CorpusSpec(
                CORPUS_GSON_NEW, "Gson (ecaa5711)", "gson", "ecaa5711", false, 0, 2000));
        specs.put(CORPUS_GSON_OLD, new BenchmarkModels.CorpusSpec(
                CORPUS_GSON_OLD, "Gson Old (03337640)", "gson", "03337640", false, 0, 2000));
        specs.put(CORPUS_MYBATIS_NEW, new BenchmarkModels.CorpusSpec(
                CORPUS_MYBATIS_NEW, "MyBatis-3 (bd58d4b1)", "mybatis-3", "bd58d4b1", false, 0, 2000));
        specs.put(CORPUS_MYBATIS_OLD, new BenchmarkModels.CorpusSpec(
                CORPUS_MYBATIS_OLD, "MyBatis-3 Old (a0f2a954)", "mybatis-3", "a0f2a954", false, 0, 2000));
        // 合成 L/XL 明确提高实验专用 maxFiles 上限，避免被默认 2000 文件上限截断
        specs.put(CORPUS_SYNTHETIC_L, new BenchmarkModels.CorpusSpec(
                CORPUS_SYNTHETIC_L, "Synthetic-L (~10k chunks, expanded from MyBatis-3 bd58d4b1)",
                "mybatis-3", "bd58d4b1", true, 10_000, 50_000));
        specs.put(CORPUS_SYNTHETIC_XL, new BenchmarkModels.CorpusSpec(
                CORPUS_SYNTHETIC_XL, "Synthetic-XL (~30k chunks, expanded from MyBatis-3 bd58d4b1)",
                "mybatis-3", "bd58d4b1", true, 30_000, 100_000));
        return specs;
    }

    /**
     * 确保指定语料已提取/生成到本地目录并返回该目录路径（幂等复用）。
     *
     * @param corpusId 语料 ID
     * @return 语料源码根目录
     */
    public Path ensureCorpusPrepared(String corpusId) {
        BenchmarkModels.CorpusSpec spec = standardSpecs().get(corpusId);
        if (spec == null) {
            throw new IllegalArgumentException("未知的实验语料 ID: " + corpusId);
        }
        return ensureCorpusPrepared(spec);
    }

    /**
     * 确保指定语料规格已提取/生成到 {@code target/jvm-benchmark/corpora/<corpusId>/}。
     *
     * @param spec 语料规格
     * @return 语料根目录
     */
    public Path ensureCorpusPrepared(BenchmarkModels.CorpusSpec spec) {
        Path targetDir = corporaRoot.resolve(spec.corpusId());
        Path readyMarker = targetDir.resolve(READY_MARKER_FILE);
        if (Files.isRegularFile(readyMarker)) {
            return targetDir;
        }
        try {
            if (Files.exists(targetDir)) {
                deleteDirectoryQuietly(targetDir);
            }
            Files.createDirectories(targetDir);

            Path repoDir = evalReposRoot.resolve(spec.repoDirName());
            if (!GitTreeSourceLoader.isLocalGitRepoAvailable(repoDir)) {
                throw new IllegalStateException("本地基准仓库不可用: " + repoDir.toAbsolutePath());
            }

            List<GitTreeSourceLoader.LoadedSourceFile> baseFiles =
                    GitTreeSourceLoader.loadMainJavaFiles(repoDir, spec.commitSha());
            if (baseFiles.isEmpty()) {
                throw new IllegalStateException("仓库 " + spec.repoDirName() + "@" + spec.commitSha() + " 未提取到主源码 Java 文件");
            }

            int writtenFiles;
            int estimatedChunks;
            if (!spec.synthetic()) {
                writtenFiles = writeRealCorpusFiles(targetDir, baseFiles);
                estimatedChunks = -1;
            } else {
                ExpansionStats stats = writeSyntheticExpandedCorpus(targetDir, baseFiles, spec.targetChunks());
                writtenFiles = stats.writtenFiles();
                estimatedChunks = stats.estimatedChunks();
            }

            String summary = "corpusId=" + spec.corpusId()
                    + "\nsynthetic=" + spec.synthetic()
                    + "\nsourceRepo=" + spec.repoDirName()
                    + "\ncommitSha=" + spec.commitSha()
                    + "\nwrittenFiles=" + writtenFiles
                    + "\nestimatedChunks=" + estimatedChunks + "\n";
            Files.writeString(readyMarker, summary, StandardCharsets.UTF_8);
            return targetDir;
        } catch (IOException ex) {
            throw new IllegalStateException("准备基准语料失败: " + spec.corpusId(), ex);
        }
    }

    /**
     * 对单份 Java 源码执行确定性命名空间重命名，使扩增分片具备独立的目录路径、包名与内容哈希。
     *
     * @param source      原始 Java 源码
     * @param shardPrefix 分片包前缀（如 {@code benchshard001}）
     * @return 重写后的 Java 源码
     */
    public static String rewriteSourceForShard(String source, String shardPrefix) {
        Matcher matcher = PACKAGE_LINE_PATTERN.matcher(source);
        if (matcher.find()) {
            String rewritten = matcher.replaceFirst("$1" + shardPrefix + ".$2$3");
            return "// benchmark-shard: " + shardPrefix + "\n" + rewritten;
        }
        return "// benchmark-shard: " + shardPrefix + "\npackage " + shardPrefix + ";\n" + source;
    }

    private int writeRealCorpusFiles(Path targetDir, List<GitTreeSourceLoader.LoadedSourceFile> files) throws IOException {
        int count = 0;
        for (GitTreeSourceLoader.LoadedSourceFile file : files) {
            Path dest = targetDir.resolve(file.filePath()).normalize();
            if (!dest.startsWith(targetDir)) {
                throw new IllegalStateException("检测到非法相对路径: " + file.filePath());
            }
            Files.createDirectories(dest.getParent());
            Files.writeString(dest, file.content(), StandardCharsets.UTF_8);
            count++;
        }
        return count;
    }

    private ExpansionStats writeSyntheticExpandedCorpus(Path targetDir,
                                                        List<GitTreeSourceLoader.LoadedSourceFile> baseFiles,
                                                        int targetChunks) throws IOException {
        // 先在内存中按生产解析器估算单份基础语料每个文件的切片数，确保确定性精确逼近目标切片量（~10k / ~30k）
        CodePulseProperties props = new CodePulseProperties();
        props.getGithub().setMaxFiles(100_000);
        RepositoryCodeParser parser = new RepositoryCodeParser(props, new JavaAstCodeParser(), new GenericCodeSplitter());

        int[] chunksPerFile = new int[baseFiles.size()];
        int baseTotalChunks = 0;
        for (int i = 0; i < baseFiles.size(); i++) {
            GitTreeSourceLoader.LoadedSourceFile f = baseFiles.get(i);
            List<ParsedCodeChunk> parsed = parser.parseSingleFile(f.filePath(), "java", f.content());
            chunksPerFile[i] = parsed.size();
            baseTotalChunks += parsed.size();
        }
        if (baseTotalChunks <= 0) {
            throw new IllegalStateException("合成扩增基础语料切片数为 0");
        }

        int writtenFiles = 0;
        int accumulatedChunks = 0;
        int shardIdx = 0;

        while (accumulatedChunks < targetChunks) {
            shardIdx++;
            String shardPrefix = String.format("benchshard%03d", shardIdx);
            for (int i = 0; i < baseFiles.size(); i++) {
                if (accumulatedChunks >= targetChunks) {
                    break;
                }
                GitTreeSourceLoader.LoadedSourceFile file = baseFiles.get(i);
                String shardRelativePath = "src/main/java/" + shardPrefix + "/" + stripLeadingMainJava(file.filePath());
                Path dest = targetDir.resolve(shardRelativePath).normalize();
                if (!dest.startsWith(targetDir)) {
                    throw new IllegalStateException("合成语料目标路径越界: " + shardRelativePath);
                }
                Files.createDirectories(dest.getParent());
                String rewritten = rewriteSourceForShard(file.content(), shardPrefix);
                Files.writeString(dest, rewritten, StandardCharsets.UTF_8);
                writtenFiles++;
                accumulatedChunks += chunksPerFile[i];
            }
        }
        return new ExpansionStats(writtenFiles, accumulatedChunks);
    }

    private String stripLeadingMainJava(String path) {
        String normalized = path.replace('\\', '/');
        int idx = normalized.indexOf("src/main/java/");
        if (idx >= 0) {
            return normalized.substring(idx + "src/main/java/".length());
        }
        return normalized;
    }

    private void deleteDirectoryQuietly(Path dir) throws IOException {
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 忽略清理中的瞬态异常
                }
            });
        }
    }

    private record ExpansionStats(int writtenFiles, int estimatedChunks) {
    }
}

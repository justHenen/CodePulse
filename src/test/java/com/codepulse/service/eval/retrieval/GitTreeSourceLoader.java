package com.codepulse.service.eval.retrieval;

import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.filter.PathFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * 基于 JGit 的只读历史树源码加载器。
 * <p>
 * 直接从本地仓库的指定历史 Commit SHA 读取源码树，不修改工作区 HEAD 或检出任何文件，
 * 用于 1A 真实树证据校验与 1B 真实仓库离线 dry run（严格筛选主源码 Java 文件）。
 */
public final class GitTreeSourceLoader {

    private static final long MAX_FILE_SIZE_BYTES = 512L * 1024L;
    private static final Set<String> IGNORED_SEGMENTS = Set.of(
            ".git", ".github", ".mvn", "target", "build", "dist", "out", "node_modules"
    );

    private GitTreeSourceLoader() {
    }

    /**
     * 检查本地 Git 仓库目录是否可用（含 {@code .git} 目录或裸仓库对象）。
     *
     * @param repoDir 本地仓库目录
     * @return 是否可读
     */
    public static boolean isLocalGitRepoAvailable(Path repoDir) {
        return repoDir != null && Files.exists(repoDir.resolve(".git"));
    }

    /**
     * 按固定路径从指定历史 Commit 读取单个源码文件的行列表（1-based 索引对应 {@code list.get(line - 1)}）。
     *
     * @param repoDir   本地克隆仓库目录
     * @param commitSha 目标 Commit SHA
     * @param filePath  POSIX 相对文件路径
     * @return 若文件存在则返回按行切分的源码内容；否则返回 {@link Optional#empty()}
     */
    public static Optional<List<String>> readFileLinesAtCommit(Path repoDir, String commitSha, String filePath) {
        try (Repository repository = openRepository(repoDir);
             RevWalk revWalk = new RevWalk(repository)) {
            RevCommit commit = resolveCommit(repository, revWalk, commitSha, repoDir);
            try (TreeWalk treeWalk = new TreeWalk(repository)) {
                treeWalk.addTree(commit.getTree());
                treeWalk.setRecursive(true);
                treeWalk.setFilter(PathFilter.create(filePath));
                if (!treeWalk.next()) {
                    return Optional.empty();
                }
                ObjectLoader loader = repository.open(treeWalk.getObjectId(0));
                String text = new String(loader.getBytes(), StandardCharsets.UTF_8);
                return Optional.of(splitLines(text));
            }
        } catch (IOException ex) {
            throw new IllegalStateException("读取 Git 历史树文件失败: repo=" + repoDir
                    + ", commit=" + commitSha + ", file=" + filePath, ex);
        }
    }

    /**
     * 从指定历史 Commit 只读加载全部主源码 Java 文件（严格匹配 {@code src/main/java/.../*.java}，
     * 排除 {@code src/test/}、示例目录及二进制/超限文件），并按 POSIX 相对路径字典序稳定排序。
     *
     * @param repoDir   本地克隆仓库目录
     * @param commitSha 目标 Commit SHA
     * @return 有序主源码 Java 文件列表
     */
    public static List<LoadedSourceFile> loadMainJavaFiles(Path repoDir, String commitSha) {
        List<LoadedSourceFile> files = new ArrayList<>();
        try (Repository repository = openRepository(repoDir);
             RevWalk revWalk = new RevWalk(repository)) {
            RevCommit commit = resolveCommit(repository, revWalk, commitSha, repoDir);
            try (TreeWalk treeWalk = new TreeWalk(repository)) {
                treeWalk.addTree(commit.getTree());
                treeWalk.setRecursive(true);
                while (treeWalk.next()) {
                    String path = treeWalk.getPathString().replace('\\', '/');
                    if (!isMainJavaSourcePath(path)) {
                        continue;
                    }
                    ObjectLoader loader = repository.open(treeWalk.getObjectId(0));
                    long size = loader.getSize();
                    if (size <= 0L || size > MAX_FILE_SIZE_BYTES) {
                        continue;
                    }
                    byte[] bytes = loader.getBytes();
                    if (looksBinary(bytes)) {
                        continue;
                    }
                    String content = new String(bytes, StandardCharsets.UTF_8);
                    files.add(new LoadedSourceFile(path, content, splitLines(content).size(), bytes.length));
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("遍历 Git 历史树主源码 Java 文件失败: repo=" + repoDir
                    + ", commit=" + commitSha, ex);
        }
        files.sort(Comparator.comparing(LoadedSourceFile::filePath));
        return files;
    }

    /**
     * 判断给定仓库相对路径是否属于主源码 Java 文件（{@code src/main/java/.../*.java}）。
     *
     * @param relativePath POSIX 相对路径
     * @return 是否为主源码 Java 文件
     */
    public static boolean isMainJavaSourcePath(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            return false;
        }
        String normalized = relativePath.replace('\\', '/');
        String lower = normalized.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".java")) {
            return false;
        }
        if (lower.startsWith("src/test/") || lower.contains("/src/test/")) {
            return false;
        }
        if (!(lower.startsWith("src/main/java/") || lower.contains("/src/main/java/"))) {
            return false;
        }
        String[] segments = normalized.split("/");
        for (int i = 0; i < segments.length - 1; i++) {
            if (IGNORED_SEGMENTS.contains(segments[i])) {
                return false;
            }
        }
        return true;
    }

    private static Repository openRepository(Path repoDir) throws IOException {
        Path gitDir = repoDir.resolve(".git");
        if (!Files.exists(gitDir)) {
            throw new IllegalStateException("本地评测仓库不存在: " + repoDir.toAbsolutePath());
        }
        return new FileRepositoryBuilder()
                .setGitDir(gitDir.toFile())
                .readEnvironment()
                .findGitDir()
                .build();
    }

    private static RevCommit resolveCommit(Repository repository, RevWalk revWalk, String commitSha, Path repoDir)
            throws IOException {
        ObjectId commitId = repository.resolve(commitSha);
        if (commitId == null) {
            throw new IllegalStateException("仓库 " + repoDir + " 中未找到目标 Commit: " + commitSha);
        }
        return revWalk.parseCommit(commitId);
    }

    private static List<String> splitLines(String source) {
        String normalized = source.replace("\r\n", "\n").replace("\r", "\n");
        String[] raw = normalized.split("\n", -1);
        List<String> list = new ArrayList<>(raw.length);
        for (String line : raw) {
            list.add(line);
        }
        return list;
    }

    private static boolean looksBinary(byte[] bytes) {
        int probe = Math.min(bytes.length, 4096);
        for (int i = 0; i < probe; i++) {
            if (bytes[i] == 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 从 Git 历史树加载的单个主源码 Java 文件快照。
     *
     * @param filePath   POSIX 相对路径
     * @param content    UTF-8 源码全文
     * @param lineCount  总行数
     * @param byteLength 原始字节数
     */
    public record LoadedSourceFile(
            String filePath,
            String content,
            int lineCount,
            long byteLength
    ) {
    }
}

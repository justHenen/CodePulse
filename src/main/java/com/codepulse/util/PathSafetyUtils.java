package com.codepulse.util;

import com.codepulse.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;

/**
 * 本地工作区与克隆源码路径安全工具类。
 * <p>
 * 强制执行规范路径前缀校验与符号链接逃逸拦截，防止路径穿越（Path Traversal / Zip Slip）攻击。
 */
@Slf4j
public final class PathSafetyUtils {

    private PathSafetyUtils() {
    }

    /**
     * 将相对路径安全解析至基准目录内，严禁通过 {@code ..}、绝对路径或驱动器盘符逃逸基准根目录。
     *
     * @param baseDir      受控基准根目录
     * @param relativePath 相对子路径
     * @return 校验通过后的规范绝对路径
     */
    public static Path resolveSafeChild(Path baseDir, String relativePath) {
        if (baseDir == null || relativePath == null || relativePath.isBlank()) {
            throw new BusinessException(400, "路径参数不能为空");
        }
        if (relativePath.indexOf('\0') >= 0) {
            throw new BusinessException(400, "路径包含非法空字节");
        }
        String normalizedInput = relativePath.replace('\\', '/');
        if (normalizedInput.startsWith("/") || normalizedInput.matches("^[A-Za-z]:.*")) {
            throw new BusinessException(400, "禁止使用绝对路径访问受控工作区");
        }
        Path baseAbs = baseDir.toAbsolutePath().normalize();
        Path resolved = baseAbs.resolve(normalizedInput).normalize();
        if (!resolved.startsWith(baseAbs) || resolved.equals(baseAbs)) {
            throw new BusinessException(400, "检测到非法路径穿越尝试，已拒绝访问");
        }
        return resolved;
    }

    /**
     * 严格校验并规范化仓库内部 POSIX 相对路径（用于受控源码片段查看与 ZIP 快照内文件读取，彻底阻断路径穿越）。
     *
     * @param rawPath 客户端传入的仓库内相对路径
     * @return 规范化后的安全 POSIX 相对路径（如 {@code src/main/java/com/codepulse/App.java}）
     */
    public static String normalizeSafeRepoRelativePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new BusinessException(400, "filePath 不能为空");
        }
        String trimmed = rawPath.trim();
        if (trimmed.length() > 512) {
            throw new BusinessException(400, "filePath 长度超出允许上限");
        }
        if (trimmed.indexOf('\0') >= 0 || trimmed.indexOf('\\') >= 0) {
            throw new BusinessException(400, "检测到非法路径字符，已拒绝访问");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                throw new BusinessException(400, "路径包含非法控制字符，已拒绝访问");
            }
        }
        if (trimmed.startsWith("/") || trimmed.matches("^[A-Za-z]:.*") || trimmed.contains("://")) {
            throw new BusinessException(400, "禁止使用绝对路径或协议地址访问仓库源码");
        }
        String[] segments = trimmed.split("/", -1);
        StringBuilder normalized = new StringBuilder();
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                throw new BusinessException(400, "检测到非法路径穿越段，已拒绝访问");
            }
            if (!normalized.isEmpty()) {
                normalized.append('/');
            }
            normalized.append(seg);
        }
        return normalized.toString();
    }

    /**
     * 校验候选文件是否为仓库根目录内部的安全普通文件（拒绝符号链接及其目标指向目录外的逃逸文件）。
     *
     * @param repoRoot  克隆仓库根目录
     * @param candidate 候选源码文件路径
     * @return {@code true} 表示安全可读；{@code false} 表示应跳过
     */
    public static boolean isSafeRegularFileInsideRoot(Path repoRoot, Path candidate) {
        if (repoRoot == null || candidate == null) {
            return false;
        }
        if (Files.isSymbolicLink(candidate)) {
            log.warn("跳过符号链接文件以防路径逃逸: {}", candidate);
            return false;
        }
        if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try {
            Path rootAbs = repoRoot.toAbsolutePath().normalize();
            Path candidateAbs = candidate.toAbsolutePath().normalize();
            if (!candidateAbs.startsWith(rootAbs)) {
                log.warn("拦截逻辑路径越界文件: root={}, candidate={}", rootAbs, candidateAbs);
                return false;
            }
            Path rootReal = repoRoot.toRealPath();
            Path candidateReal = candidate.toRealPath();
            if (!candidateReal.startsWith(rootReal)) {
                log.warn("拦截真实路径越界文件: rootReal={}, candidateReal={}", rootReal, candidateReal);
                return false;
            }
            return true;
        } catch (IOException ex) {
            log.warn("路径规范化校验失败，已跳过文件: path={}, reason={}", candidate, ex.getMessage());
            return false;
        }
    }

    /**
     * 将仓库内文件转换为统一 POSIX 分隔符（{@code /}）的相对路径。
     *
     * @param repoRoot 仓库根目录
     * @param file     仓库内文件
     * @return POSIX 格式相对路径（如 {@code src/main/java/com/example/App.java}）
     */
    public static String toPosixRelativePath(Path repoRoot, Path file) {
        Path rootAbs = repoRoot.toAbsolutePath().normalize();
        Path fileAbs = file.toAbsolutePath().normalize();
        if (!fileAbs.startsWith(rootAbs)) {
            throw new BusinessException(400, "文件超出仓库根目录范围");
        }
        return rootAbs.relativize(fileAbs).toString().replace('\\', '/');
    }

    /**
     * 递归删除受控临时目录，兼容 Windows 平台下 JGit 只读对象文件清理。
     *
     * @param targetDir 待清理目录
     */
    public static void deleteDirectoryRecursively(Path targetDir) {
        if (targetDir == null || !Files.exists(targetDir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            Files.walkFileTree(targetDir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    makeWritableQuietly(file);
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    makeWritableQuietly(dir);
                    Files.deleteIfExists(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ex) {
            log.warn("清理临时工作目录失败（不影响主流程）: dir={}, reason={}", targetDir, ex.getMessage());
        }
    }

    private static void makeWritableQuietly(Path path) {
        try {
            if (!Files.isSymbolicLink(path)) {
                path.toFile().setWritable(true);
            }
        } catch (Exception ignored) {
            // 忽略只读标志清除失败，由后续 deleteIfExists 决定是否上报
        }
    }
}

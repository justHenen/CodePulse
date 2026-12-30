package com.codepulse.service.eval.retrieval;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 1C 索引向量批次断点续跑本地缓存（存放于 {@code target/eval-retrieval/live/vector-cache/}）。
 * <p>
 * 按「模型名 + 实际 {@code buildEmbeddingText(4000)} 文本序列 SHA-256 指纹」键控每个 16 条向量批次，
 * 以紧凑二进制格式原子落盘（先写 {@code .tmp} 再移动替换），确保中断重试或重复评测时跳过已完成批次，
 * 避免重复请求上游 Embedding API；读取时校验魔数、模型、指纹、条数与有限浮点值，损坏文件自动回退重算。
 */
public final class LiveEvalVectorCache {

    private static final int MAGIC = 0x43505643; // "CPVC"
    private static final int FORMAT_VERSION = 1;

    private final Path cacheRootDir;

    /**
     * 构造本地向量批次缓存管理器。
     *
     * @param cacheRootDir 缓存根目录（如 {@code target/eval-retrieval/live/vector-cache}）
     */
    public LiveEvalVectorCache(Path cacheRootDir) {
        this.cacheRootDir = Objects.requireNonNull(cacheRootDir, "cacheRootDir 不能为空");
    }

    /**
     * 计算某 16 条批次输入文本集合的确定性内容指纹（绑定模型标识与每条实际输入文本）。
     *
     * @param embeddingModel Embedding 模型名（如 {@code BAAI/bge-m3}）
     * @param batchTexts     批次内有序实际输入文本列表
     * @return 64 位十六进制 SHA-256 指纹
     */
    public static String computeBatchFingerprint(String embeddingModel, List<String> batchTexts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(embeddingModel.getBytes(StandardCharsets.UTF_8));
            md.update((byte) '\n');
            md.update(Integer.toString(batchTexts.size()).getBytes(StandardCharsets.UTF_8));
            for (String text : batchTexts) {
                String safe = text == null ? "" : text;
                md.update((byte) '\n');
                md.update(Integer.toString(safe.length()).getBytes(StandardCharsets.UTF_8));
                md.update((byte) ':');
                md.update(safe.getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JVM 缺少 SHA-256 算法", ex);
        }
    }

    /**
     * 尝试读取指定批次的已缓存向量列表；若不存在、指纹不匹配或文件损坏则返回 {@link Optional#empty()}。
     *
     * @param scopeKey         索引作用域目录名（含 storageRepoId、策略与短 SHA）
     * @param batchIndex       0-based 批次序号
     * @param embeddingModel   期望 Embedding 模型名
     * @param batchFingerprint 期望批次内容指纹
     * @param expectedCount    期望批次向量条数
     * @return 校验通过的浮点向量列表
     */
    public Optional<List<float[]>> loadBatch(String scopeKey,
                                             int batchIndex,
                                             String embeddingModel,
                                             String batchFingerprint,
                                             int expectedCount) {
        Path file = resolveBatchFile(scopeKey, batchIndex, batchFingerprint);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            int magic = in.readInt();
            int version = in.readInt();
            if (magic != MAGIC || version != FORMAT_VERSION) {
                return Optional.empty();
            }
            String storedModel = in.readUTF();
            String storedFingerprint = in.readUTF();
            int count = in.readInt();
            int dim = in.readInt();
            if (!embeddingModel.equals(storedModel)
                    || !batchFingerprint.equals(storedFingerprint)
                    || count != expectedCount
                    || dim <= 0
                    || dim > 16_384) {
                return Optional.empty();
            }
            List<float[]> vectors = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                float[] vec = new float[dim];
                for (int d = 0; d < dim; d++) {
                    float v = in.readFloat();
                    if (!Float.isFinite(v)) {
                        return Optional.empty();
                    }
                    vec[d] = v;
                }
                vectors.add(vec);
            }
            return Optional.of(vectors);
        } catch (IOException ex) {
            return Optional.empty();
        }
    }

    /**
     * 将单个向量批次原子写入本地缓存文件。
     *
     * @param scopeKey         索引作用域目录名
     * @param batchIndex       0-based 批次序号
     * @param embeddingModel   Embedding 模型名
     * @param batchFingerprint 批次内容指纹
     * @param vectors          非空且维度一致的浮点向量列表
     */
    public void saveBatch(String scopeKey,
                          int batchIndex,
                          String embeddingModel,
                          String batchFingerprint,
                          List<float[]> vectors) throws IOException {
        if (vectors == null || vectors.isEmpty()) {
            return;
        }
        int dim = vectors.get(0).length;
        if (dim <= 0) {
            throw new IllegalArgumentException("向量维度必须为正数");
        }
        Path target = resolveBatchFile(scopeKey, batchIndex, batchFingerprint);
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");

        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
            out.writeInt(MAGIC);
            out.writeInt(FORMAT_VERSION);
            out.writeUTF(embeddingModel);
            out.writeUTF(batchFingerprint);
            out.writeInt(vectors.size());
            out.writeInt(dim);
            for (float[] vec : vectors) {
                if (vec == null || vec.length != dim) {
                    throw new IllegalArgumentException("批次内向量维度不一致: expected=" + dim);
                }
                for (float v : vec) {
                    out.writeFloat(v);
                }
            }
        }
        moveAtomically(tmp, target);
    }

    /**
     * 构造单个索引的缓存作用域目录名。
     */
    public static String scopeKey(long storageRepoId,
                                  RetrievalAblationGroup.ChunkingStrategy strategy,
                                  String commitSha) {
        String shortSha = commitSha.length() <= 12 ? commitSha : commitSha.substring(0, 12);
        return storageRepoId + "-" + strategy.code() + "-" + shortSha;
    }

    Path resolveBatchFile(String scopeKey, int batchIndex, String batchFingerprint) {
        String fpShort = batchFingerprint.length() <= 16 ? batchFingerprint : batchFingerprint.substring(0, 16);
        String fileName = String.format("batch-%04d-%s.vcache", batchIndex, fpShort);
        return cacheRootDir.resolve(scopeKey).resolve(fileName);
    }

    private static void moveAtomically(Path tmp, Path target) throws IOException {
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}

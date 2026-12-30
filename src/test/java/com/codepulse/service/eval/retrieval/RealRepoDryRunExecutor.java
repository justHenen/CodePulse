package com.codepulse.service.eval.retrieval;

import com.codepulse.service.parser.GenericCodeSplitter;
import com.codepulse.service.parser.JavaAstCodeParser;
import com.codepulse.service.parser.ParsedCodeChunk;
import com.codepulse.service.retrieval.RetrievedCodeCandidate;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 真实开源仓库离线 dry run 统计执行器（1B）。
 * <p>
 * 使用 JGit 直接只读扫描 3 个固定 Commit 的主源码 Java 文件（{@code src/main/java/.../*.java}），
 * 分别复用生产 {@link GenericCodeSplitter}（最多 80 行、优先空行断开、重叠 15 行）与
 * {@link JavaAstCodeParser}（解析失败自动回退通用切分器）构建 6 套索引统计，
 * 真实调用 {@link ParsedCodeChunk#buildEmbeddingText(int)}（上限 4000 字符）统计输入字符与截断情况，
 * 并基于可解释公开公式估算 Embedding/Rerank token、批次数（batchSize=16）与五组查询调用量。
 * 全程零网络、零外部 API、零数据库写入。
 */
public class RealRepoDryRunExecutor {

    /**
     * 与生产 {@code AiProperties.SiliconFlow.embeddingMaxChars} 对齐的向量化输入字符上限。
     */
    public static final int EMBEDDING_MAX_CHARS = 4000;

    /**
     * 与生产 {@code AiProperties.SiliconFlow.embeddingBatchSize} 对齐的向量化批次大小。
     */
    public static final int EMBEDDING_BATCH_SIZE = 16;

    /**
     * 与生产 {@code AiProperties.Retrieval.rerankMaxDocChars} 对齐的 Rerank 文档输入字符上限。
     */
    public static final int RERANK_MAX_DOC_CHARS = 2500;

    private static final Pattern LEXICAL_UNIT_PATTERN = Pattern.compile(
            "[A-Za-z_][A-Za-z0-9_]*|[0-9]+|[\\u4E00-\\u9FFF]|[^\\sA-Za-z0-9_\\u4E00-\\u9FFF]"
    );

    private final JavaAstCodeParser javaAstCodeParser;
    private final GenericCodeSplitter genericCodeSplitter;

    /**
     * 构造真实仓库离线 dry run 执行器（构造器注入）。
     *
     * @param javaAstCodeParser   生产 Java AST 解析器
     * @param genericCodeSplitter 生产通用行窗切分器
     */
    public RealRepoDryRunExecutor(JavaAstCodeParser javaAstCodeParser,
                                  GenericCodeSplitter genericCodeSplitter) {
        this.javaAstCodeParser = javaAstCodeParser;
        this.genericCodeSplitter = genericCodeSplitter;
    }

    /**
     * 对数据集中定义的 3 个本地真实 Git 历史树执行全量 6 套索引离线 dry run。
     *
     * @param dataset 正式 60 题评测数据集
     * @return 完整离线 dry run 统计报告
     */
    public DryRunReport executeFromLocalRepos(RetrievalEvalDataset.DatasetDocument dataset) {
        Map<String, List<GitTreeSourceLoader.LoadedSourceFile>> filesByRepo = new LinkedHashMap<>();
        for (RetrievalEvalDataset.RepoTarget repo : dataset.repositories()) {
            Path repoDir = Path.of(repo.localDir());
            filesByRepo.put(repo.repoKey(), GitTreeSourceLoader.loadMainJavaFiles(repoDir, repo.commitSha()));
        }
        return analyzeLoadedSources(dataset, filesByRepo, "REAL_LOCAL_GIT_TREE_DRY_RUN");
    }

    /**
     * 对内存提供的源码映射执行相同统计逻辑（供无本地 {@code work/eval/} 时的离线单元测试覆盖）。
     *
     * @param dataset       评测数据集
     * @param filesByRepo   按 {@code repoKey} 分组的主源码 Java 文件列表
     * @param executionMode 执行模式标识
     * @return 完整 dry run 统计报告
     */
    public DryRunReport analyzeLoadedSources(RetrievalEvalDataset.DatasetDocument dataset,
                                             Map<String, List<GitTreeSourceLoader.LoadedSourceFile>> filesByRepo,
                                             String executionMode) {
        List<IndexBuildStats> indexStats = new ArrayList<>();
        int totalMainJavaFiles = 0;

        for (RetrievalEvalDataset.RepoTarget repo : dataset.repositories()) {
            List<GitTreeSourceLoader.LoadedSourceFile> files = filesByRepo.getOrDefault(repo.repoKey(), List.of());
            totalMainJavaFiles += files.size();
            indexStats.add(buildSingleIndexStats(repo, RetrievalAblationGroup.ChunkingStrategy.GENERIC_LINE_80_15, files));
            indexStats.add(buildSingleIndexStats(repo, RetrievalAblationGroup.ChunkingStrategy.JAVA_AST, files));
        }

        StrategyRollup genericRollup = rollupStrategy(
                RetrievalAblationGroup.ChunkingStrategy.GENERIC_LINE_80_15, indexStats);
        StrategyRollup astRollup = rollupStrategy(
                RetrievalAblationGroup.ChunkingStrategy.JAVA_AST, indexStats);

        int totalChunksAll6Indexes = genericRollup.totalChunks() + astRollup.totalChunks();
        int totalEmbeddingBatchesAll6Indexes = genericRollup.totalEmbeddingBatches() + astRollup.totalEmbeddingBatches();
        long totalEmbeddingCharsAll6Indexes = genericRollup.totalEmbeddingChars() + astRollup.totalEmbeddingChars();
        TokenEstimate totalEmbeddingTokensAll6Indexes = sumTokenEstimates(
                genericRollup.estimatedEmbeddingTokens(), astRollup.estimatedEmbeddingTokens());

        QueryCallVolumeStats queryVolume = estimateQueryCallVolume(dataset, astRollup);

        return new DryRunReport(
                LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME),
                executionMode,
                dataset.repositories().size(),
                indexStats.size(),
                totalMainJavaFiles,
                EMBEDDING_MAX_CHARS,
                EMBEDDING_BATCH_SIZE,
                RERANK_MAX_DOC_CHARS,
                RetrievalAblationRunner.AblationHyperParams.standard(),
                "硅基流动官网确认标准版 BAAI/bge-m3 与 BAAI/bge-reranker-v2-m3 当前均免费；本报告仅输出可解释字符数、token 估算、批次数与 API 调用量，不虚构价格。",
                "字符估算公式：charDiv3_5 = ceil(chars / 3.5)（Java 代码+符号经验口径）；charDiv4_0 = ceil(chars / 4.0)（保守下界）；lexicalSubword = ceil(词法单元数 * 1.15)（按标识符/数字/中文单字/标点切分并乘子词膨胀系数）。查询中文问题按 CJK/1.5 + 非CJK/4.0 与上述三口径同步估算。",
                List.copyOf(indexStats),
                genericRollup,
                astRollup,
                totalChunksAll6Indexes,
                totalEmbeddingBatchesAll6Indexes,
                totalEmbeddingCharsAll6Indexes,
                totalEmbeddingTokensAll6Indexes,
                queryVolume
        );
    }

    private IndexBuildStats buildSingleIndexStats(RetrievalEvalDataset.RepoTarget repo,
                                                  RetrievalAblationGroup.ChunkingStrategy strategy,
                                                  List<GitTreeSourceLoader.LoadedSourceFile> files) {
        List<ParsedCodeChunk> allChunks = new ArrayList<>();
        int fallbackFiles = 0;
        long totalSourceLines = 0L;

        for (GitTreeSourceLoader.LoadedSourceFile file : files) {
            totalSourceLines += file.lineCount();
            List<ParsedCodeChunk> fileChunks;
            if (strategy == RetrievalAblationGroup.ChunkingStrategy.GENERIC_LINE_80_15) {
                fileChunks = genericCodeSplitter.split(file.filePath(), "java", file.content());
            } else {
                Optional<List<ParsedCodeChunk>> astOpt = javaAstCodeParser.parse(file.filePath(), file.content());
                if (astOpt.isPresent()) {
                    fileChunks = astOpt.get();
                } else {
                    fallbackFiles++;
                    fileChunks = genericCodeSplitter.split(file.filePath(), "java", file.content());
                }
            }
            allChunks.addAll(fileChunks);
        }

        int chunkCount = allChunks.size();
        int[] chunkLines = new int[chunkCount];
        int[] rawContentChars = new int[chunkCount];
        int[] embeddingChars = new int[chunkCount];
        int[] rerankDocChars = new int[chunkCount];
        int truncatedAt4000 = 0;
        long totalEmbeddingChars = 0L;
        long totalEmbeddingLexicalUnits = 0L;
        long totalRerankDocChars = 0L;

        for (int i = 0; i < chunkCount; i++) {
            ParsedCodeChunk chunk = allChunks.get(i);
            int lines = Math.max(1, chunk.endLine() - chunk.startLine() + 1);
            int rawChars = chunk.content() == null ? 0 : chunk.content().length();

            String unclipped = chunk.buildEmbeddingText(Integer.MAX_VALUE);
            String actualEmbeddingText = chunk.buildEmbeddingText(EMBEDDING_MAX_CHARS);
            if (unclipped.length() > EMBEDDING_MAX_CHARS) {
                truncatedAt4000++;
            }

            chunkLines[i] = lines;
            rawContentChars[i] = rawChars;
            embeddingChars[i] = actualEmbeddingText.length();
            totalEmbeddingChars += actualEmbeddingText.length();
            totalEmbeddingLexicalUnits += countLexicalUnits(actualEmbeddingText);

            RetrievedCodeCandidate asCandidate = RetrievedCodeCandidate.builder()
                    .filePath(chunk.filePath())
                    .language(chunk.language())
                    .symbolType(chunk.symbolType().name())
                    .symbolName(chunk.symbolName())
                    .qualifiedName(chunk.qualifiedName())
                    .signature(chunk.signature())
                    .annotations(chunk.annotations())
                    .calledSymbols(chunk.calledSymbols())
                    .startLine(chunk.startLine())
                    .endLine(chunk.endLine())
                    .content(chunk.content())
                    .build();
            int rerankLen = asCandidate.buildRerankDocument(RERANK_MAX_DOC_CHARS).length();
            rerankDocChars[i] = rerankLen;
            totalRerankDocChars += rerankLen;
        }

        int embeddingBatches = computeBatches(chunkCount, EMBEDDING_BATCH_SIZE);
        TokenEstimate embeddingTokens = estimateTokensFromCharsAndLexical(totalEmbeddingChars, totalEmbeddingLexicalUnits);

        return new IndexBuildStats(
                repo.repoKey(),
                repo.repoId(),
                repo.commitSha(),
                strategy,
                files.size(),
                fallbackFiles,
                totalSourceLines,
                chunkCount,
                summarizeInts(chunkLines),
                summarizeInts(rawContentChars),
                summarizeInts(embeddingChars),
                totalEmbeddingChars,
                truncatedAt4000,
                embeddingTokens,
                embeddingBatches,
                summarizeInts(rerankDocChars),
                totalRerankDocChars
        );
    }

    private StrategyRollup rollupStrategy(RetrievalAblationGroup.ChunkingStrategy strategy,
                                          List<IndexBuildStats> allStats) {
        int files = 0;
        int fallbackFiles = 0;
        int chunks = 0;
        long totalEmbeddingChars = 0L;
        int truncated = 0;
        int batches = 0;
        long tokens35 = 0L;
        long tokens40 = 0L;
        long tokensLex = 0L;
        long totalRerankDocChars = 0L;

        for (IndexBuildStats s : allStats) {
            if (s.strategy() != strategy) {
                continue;
            }
            files += s.mainJavaFileCount();
            fallbackFiles += s.astFallbackFileCount();
            chunks += s.chunkCount();
            totalEmbeddingChars += s.totalEmbeddingChars();
            truncated += s.truncatedEmbeddingChunks();
            batches += s.embeddingBatches();
            tokens35 += s.estimatedEmbeddingTokens().charDiv3_5();
            tokens40 += s.estimatedEmbeddingTokens().charDiv4_0();
            tokensLex += s.estimatedEmbeddingTokens().lexicalSubword();
            totalRerankDocChars += s.totalRerankDocChars();
        }
        double avgRerankDocChars = chunks == 0 ? 0.0d : round2((double) totalRerankDocChars / chunks);
        return new StrategyRollup(
                strategy,
                files,
                fallbackFiles,
                chunks,
                totalEmbeddingChars,
                truncated,
                new TokenEstimate(tokens35, tokens40, tokensLex),
                batches,
                avgRerankDocChars
        );
    }

    private QueryCallVolumeStats estimateQueryCallVolume(RetrievalEvalDataset.DatasetDocument dataset,
                                                         StrategyRollup astRollup) {
        int questionCount = dataset.questions().size();
        RetrievalAblationRunner.AblationHyperParams params = RetrievalAblationRunner.AblationHyperParams.standard();

        long totalUniqueQueryChars = 0L;
        long totalUniqueQueryLexical = 0L;
        long totalUniqueQueryCjkAwareTokens = 0L;
        for (RetrievalEvalDataset.EvalQuestion q : dataset.questions()) {
            String text = q.question();
            totalUniqueQueryChars += text.length();
            totalUniqueQueryLexical += countLexicalUnits(text);
            totalUniqueQueryCjkAwareTokens += estimateChineseMixedTokens(text);
        }

        TokenEstimate uniqueQueryTokens = new TokenEstimate(
                (long) Math.ceil(totalUniqueQueryChars / 3.5d),
                (long) Math.ceil(totalUniqueQueryChars / 4.0d),
                Math.max(totalUniqueQueryCjkAwareTokens, (long) Math.ceil(totalUniqueQueryLexical * 1.15d))
        );

        List<GroupCallEstimate> perGroup = new ArrayList<>();
        int totalIndependentQueryEmbedCalls = 0;
        int totalVectorSearchCalls = 0;
        int totalKeywordSearchCalls = 0;
        int totalRerankCalls = 0;
        int totalMaxRerankDocPairs = 0;

        for (RetrievalAblationGroup group : RetrievalAblationGroup.values()) {
            int queryEmbedCalls = group.usesVector() ? questionCount : 0;
            int vectorCalls = group.usesVector() ? questionCount : 0;
            int keywordCalls = group.usesKeyword() ? questionCount : 0;
            int rerankCalls = group.usesRerank() ? questionCount : 0;
            int rerankPairs = rerankCalls * params.rerankCandidateLimit();

            totalIndependentQueryEmbedCalls += queryEmbedCalls;
            totalVectorSearchCalls += vectorCalls;
            totalKeywordSearchCalls += keywordCalls;
            totalRerankCalls += rerankCalls;
            totalMaxRerankDocPairs += rerankPairs;

            perGroup.add(new GroupCallEstimate(
                    group,
                    queryEmbedCalls,
                    vectorCalls,
                    keywordCalls,
                    rerankCalls,
                    rerankPairs
            ));
        }

        // E 组 Rerank 输入估算：60 题 × 最多 15 候选 × AST 切片平均 buildRerankDocument(2500) 字符 + 60 题查询字符
        long estimatedRerankInputChars = Math.round(totalMaxRerankDocPairs * astRollup.avgRerankDocChars()) + totalUniqueQueryChars;
        TokenEstimate estimatedRerankTokens = new TokenEstimate(
                (long) Math.ceil(estimatedRerankInputChars / 3.5d),
                (long) Math.ceil(estimatedRerankInputChars / 4.0d),
                (long) Math.ceil(estimatedRerankInputChars / 3.0d)
        );

        return new QueryCallVolumeStats(
                questionCount,
                totalUniqueQueryChars,
                uniqueQueryTokens,
                questionCount,
                totalIndependentQueryEmbedCalls,
                totalVectorSearchCalls,
                totalKeywordSearchCalls,
                totalRerankCalls,
                totalMaxRerankDocPairs,
                estimatedRerankInputChars,
                estimatedRerankTokens,
                List.copyOf(perGroup)
        );
    }

    /**
     * 按给定批次上限计算所需批次数。
     *
     * @param itemCount 条目总数
     * @param batchSize 单批上限
     * @return 所需批次数
     */
    public static int computeBatches(int itemCount, int batchSize) {
        if (itemCount <= 0) {
            return 0;
        }
        int safeBatch = Math.max(1, batchSize);
        return (itemCount + safeBatch - 1) / safeBatch;
    }

    /**
     * 使用可解释公式估算文本 token 数量。
     *
     * @param chars        实际字符总数
     * @param lexicalUnits 词法单元总数
     * @return 三口径 token 估算对象
     */
    public static TokenEstimate estimateTokensFromCharsAndLexical(long chars, long lexicalUnits) {
        return new TokenEstimate(
                (long) Math.ceil(chars / 3.5d),
                (long) Math.ceil(chars / 4.0d),
                (long) Math.ceil(lexicalUnits * 1.15d)
        );
    }

    /**
     * 统计源码/文本中的词法单元数量（英文标识符、数字、中文单字与标点分别计数）。
     */
    public static long countLexicalUnits(String text) {
        if (text == null || text.isEmpty()) {
            return 0L;
        }
        long count = 0L;
        Matcher matcher = LEXICAL_UNIT_PATTERN.matcher(text);
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    private static long estimateChineseMixedTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0L;
        }
        int cjk = 0;
        int other = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch >= '\u4E00' && ch <= '\u9FFF') {
                cjk++;
            } else if (!Character.isWhitespace(ch)) {
                other++;
            }
        }
        return (long) Math.ceil(cjk / 1.5d + other / 4.0d);
    }

    private static LengthDistribution summarizeInts(int[] values) {
        if (values == null || values.length == 0) {
            return new LengthDistribution(0, 0.0d, 0, 0, 0);
        }
        int[] copy = Arrays.copyOf(values, values.length);
        Arrays.sort(copy);
        long sum = 0L;
        for (int v : copy) {
            sum += v;
        }
        return new LengthDistribution(
                copy[0],
                round2((double) sum / copy.length),
                percentileInt(copy, 0.50d),
                percentileInt(copy, 0.95d),
                copy[copy.length - 1]
        );
    }

    private static int percentileInt(int[] sorted, double p) {
        int idx = (int) Math.ceil(p * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, idx))];
    }

    private static TokenEstimate sumTokenEstimates(TokenEstimate a, TokenEstimate b) {
        return new TokenEstimate(
                a.charDiv3_5() + b.charDiv3_5(),
                a.charDiv4_0() + b.charDiv4_0(),
                a.lexicalSubword() + b.lexicalSubword()
        );
    }

    private static double round2(double v) {
        return Math.round(v * 100.0d) / 100.0d;
    }

    /**
     * 数值分布摘要（最小值、均值、P50、P95、最大值）。
     */
    public record LengthDistribution(
            int min,
            double avg,
            int p50,
            int p95,
            int max
    ) {
    }

    /**
     * 可解释多口径 token 估算结果。
     *
     * @param charDiv3_5     按 {@code ceil(chars / 3.5)} 估算（代码场景经验值）
     * @param charDiv4_0     按 {@code ceil(chars / 4.0)} 估算（保守下界）
     * @param lexicalSubword 按词法单元数 × 1.15 子词系数估算
     */
    public record TokenEstimate(
            long charDiv3_5,
            long charDiv4_0,
            long lexicalSubword
    ) {
    }

    /**
     * 单套索引（1 仓 × 1 切分策略）的真实切片与向量化输入统计。
     */
    public record IndexBuildStats(
            String repoKey,
            Long repoId,
            String commitSha,
            RetrievalAblationGroup.ChunkingStrategy strategy,
            int mainJavaFileCount,
            int astFallbackFileCount,
            long totalSourceLines,
            int chunkCount,
            LengthDistribution chunkLineLength,
            LengthDistribution rawContentCharLength,
            LengthDistribution embeddingInputCharLength,
            long totalEmbeddingChars,
            int truncatedEmbeddingChunks,
            TokenEstimate estimatedEmbeddingTokens,
            int embeddingBatches,
            LengthDistribution rerankDocCharLength,
            long totalRerankDocChars
    ) {
    }

    /**
     * 按切分策略汇总 3 仓统计结果。
     */
    public record StrategyRollup(
            RetrievalAblationGroup.ChunkingStrategy strategy,
            int totalMainJavaFiles,
            int totalAstFallbackFiles,
            int totalChunks,
            long totalEmbeddingChars,
            int totalTruncatedChunks,
            TokenEstimate estimatedEmbeddingTokens,
            int totalEmbeddingBatches,
            double avgRerankDocChars
    ) {
    }

    /**
     * 单个实验组在 60 题评测中的查询与重排调用量估算。
     */
    public record GroupCallEstimate(
            RetrievalAblationGroup group,
            int queryEmbeddingCalls,
            int vectorSearchCalls,
            int keywordSearchCalls,
            int rerankApiCalls,
            int maxRerankDocPairs
    ) {
    }

    /**
     * 60 题五组查询与重排总调用量估算。
     */
    public record QueryCallVolumeStats(
            int totalQuestions,
            long uniqueQueryTotalChars,
            TokenEstimate uniqueQueryTokens,
            int sharedQueryEmbeddingCalls,
            int independentQueryEmbeddingCalls,
            int totalVectorSearchCalls,
            int totalKeywordSearchCalls,
            int totalRerankApiCalls,
            int totalMaxRerankDocPairs,
            long estimatedRerankInputChars,
            TokenEstimate estimatedRerankTokens,
            List<GroupCallEstimate> perGroup
    ) {
    }

    /**
     * 真实仓库离线 dry run 完整报告载体（JSON 序列化根对象）。
     */
    public record DryRunReport(
            String generatedAt,
            String executionMode,
            int repositoryCount,
            int indexCount,
            int totalMainJavaFiles,
            int embeddingMaxChars,
            int embeddingBatchSize,
            int rerankMaxDocChars,
            RetrievalAblationRunner.AblationHyperParams hyperParams,
            String pricingNote,
            String tokenEstimationFormulaNote,
            List<IndexBuildStats> indexes,
            StrategyRollup genericLineRollup,
            StrategyRollup javaAstRollup,
            int totalChunksAll6Indexes,
            int totalEmbeddingBatchesAll6Indexes,
            long totalEmbeddingCharsAll6Indexes,
            TokenEstimate totalEmbeddingTokensAll6Indexes,
            QueryCallVolumeStats queryCallVolume
    ) {
    }
}

package com.codepulse.enums;

import java.util.Locale;

/**
 * PR 智能 Code Review 四大审查维度枚举。
 */
public enum ReviewDimension {

    /**
     * 安全维度（SSRF、路径穿越、注入攻击、密钥泄露、鉴权缺陷、Prompt 注入等）。
     */
    SECURITY("安全"),

    /**
     * 并发与事务维度（事务失效、长事务套慢 IO、ThreadLocal 泄漏、分布式锁与线程安全等）。
     */
    CONCURRENCY_TRANSACTION("并发与事务"),

    /**
     * 性能维度（N+1 查询、无界集合/线程池 OOM、连接/流泄漏、大对象重复开销等）。
     */
    PERFORMANCE("性能"),

    /**
     * 工程规范维度（依赖注入、异常吞栈、空指针边界、状态机一致性与可维护性等）。
     */
    CODE_QUALITY("规范");

    private final String displayName;

    ReviewDimension(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }

    /**
     * 将大模型输出的中英文维度字符串规整为标准四大审查维度。
     *
     * @param raw 原始维度文本
     * @return 标准维度枚举
     */
    public static ReviewDimension normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            return CODE_QUALITY;
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if (upper.contains("SEC") || raw.contains("安全")) {
            return SECURITY;
        }
        if (upper.contains("CONCUR") || upper.contains("TRANSACT") || upper.contains("LOCK")
                || raw.contains("并发") || raw.contains("事务")) {
            return CONCURRENCY_TRANSACTION;
        }
        if (upper.contains("PERF") || raw.contains("性能")) {
            return PERFORMANCE;
        }
        return CODE_QUALITY;
    }
}

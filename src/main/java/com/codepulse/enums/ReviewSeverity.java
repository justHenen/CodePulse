package com.codepulse.enums;

import java.util.Locale;

/**
 * PR 智能 Code Review 缺陷严重级别枚举。
 */
public enum ReviewSeverity {

    /**
     * P0：阻断合入级缺陷（如安全漏洞、数据损坏、事务失效导致资金/状态错乱、必然 OOM 或死锁）。
     */
    P0(0, "阻断合入"),

    /**
     * P1：高优先级缺陷（如并发竞态隐患、长事务套外部 IO、明显 N+1 性能退化、边界异常未处理）。
     */
    P1(1, "严重缺陷"),

    /**
     * P2：代码质量与工程规范优化建议（如可读性、构造器注入、日志脱敏、契约注释完善）。
     */
    P2(2, "规范建议");

    private final int priority;
    private final String label;

    ReviewSeverity(int priority, String label) {
        this.priority = priority;
        this.label = label;
    }

    public int getPriority() {
        return priority;
    }

    public String getLabel() {
        return label;
    }

    /**
     * 将模型输出的任意大小写或别名安全规整为标准严重级别（缺省兜底为 {@link #P2}）。
     *
     * @param raw 原始级别文本
     * @return 标准严重级别枚举
     */
    public static ReviewSeverity normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            return P2;
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if (upper.startsWith("P0") || upper.contains("CRITICAL") || upper.contains("BLOCKER")) {
            return P0;
        }
        if (upper.startsWith("P1") || upper.contains("HIGH") || upper.contains("MAJOR")) {
            return P1;
        }
        return P2;
    }
}

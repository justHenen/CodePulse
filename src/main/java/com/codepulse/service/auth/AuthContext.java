package com.codepulse.service.auth;

/**
 * 基于 {@link ThreadLocal} 的当前请求认证与每日额度日期上下文持有器。
 * <p>
 * 由拦截器在 {@code preHandle} 写入、在 {@code afterCompletion} 与 {@code afterConcurrentHandlingStarted}
 * 强制调用 {@link #clear()} 清理，杜绝 Tomcat 线程池复用导致的跨用户身份与退额日期串号。
 */
public final class AuthContext {

    private static final ThreadLocal<AuthPrincipal> CURRENT = new ThreadLocal<>();
    private static final ThreadLocal<String> QUOTA_DATE = new ThreadLocal<>();

    private AuthContext() {
    }

    /**
     * 绑定当前请求线程的已认证主体。
     *
     * @param principal 认证主体
     */
    public static void set(AuthPrincipal principal) {
        if (principal == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(principal);
        }
    }

    /**
     * 获取当前请求线程的认证主体（未登录返回 {@code null}）。
     *
     * @return 当前登录主体或 {@code null}
     */
    public static AuthPrincipal get() {
        return CURRENT.get();
    }

    /**
     * 记录当前请求预扣减每日 AI 额度时使用的自然日（{@code yyyyMMdd}），确保跨零点退额精确归属原扣减日。
     *
     * @param quotaDate 自然日字符串（可为 {@code null}）
     */
    public static void setQuotaDate(String quotaDate) {
        if (quotaDate == null || quotaDate.isBlank()) {
            QUOTA_DATE.remove();
        } else {
            QUOTA_DATE.set(quotaDate);
        }
    }

    /**
     * 获取当前请求预扣减每日 AI 额度时使用的自然日（未扣减则返回 {@code null}）。
     *
     * @return 自然日字符串（{@code yyyyMMdd}）或 {@code null}
     */
    public static String getQuotaDate() {
        return QUOTA_DATE.get();
    }

    /**
     * 强制清空当前线程绑定的全部认证与额度上下文（必须在请求结束或异步切出时无条件执行）。
     */
    public static void clear() {
        CURRENT.remove();
        QUOTA_DATE.remove();
    }
}

package com.codepulse.service.queue;

/**
 * 围栏令牌失效或租约丢失异常（用于触发短事务回滚并令僵尸 Worker 静默退出，绝不覆写终态或误删外部向量）。
 */
public class StaleFenceTokenException extends RuntimeException {

    private final boolean timedOut;

    public StaleFenceTokenException(String message) {
        this(message, false);
    }

    public StaleFenceTokenException(String message, boolean timedOut) {
        super(message);
        this.timedOut = timedOut;
    }

    public boolean isTimedOut() {
        return timedOut;
    }
}

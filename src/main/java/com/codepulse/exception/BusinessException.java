package com.codepulse.exception;

import lombok.Getter;

/**
 * 自定义可预期业务异常。
 * <p>
 * 用于在 Service 层主动拦截非法输入、越权操作、资源不存在或上游限流等预期内异常，
 * 交由 {@link GlobalExceptionHandler} 统一转换为标准 {@link com.codepulse.common.Result} 响应。
 */
@Getter
public class BusinessException extends RuntimeException {

    /**
     * 业务错误码（如 400 / 401 / 403 / 404 / 409 / 503）。
     */
    private final int code;

    /**
     * 构造自定义业务异常。
     *
     * @param code    业务错误码
     * @param message 面向客户端的友好错误说明
     */
    public BusinessException(int code, String message) {
        super(message);
        this.code = code;
    }
}

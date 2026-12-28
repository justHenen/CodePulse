package com.codepulse.common;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 全局统一 REST 响应包装类。
 *
 * @param <T> 响应业务数据载荷类型
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class Result<T> {

    /**
     * 业务状态码（{@code 200} 表示成功，其余表示客户端错误或服务端异常）。
     */
    private int code;

    /**
     * 面向调用方的中文结果说明。
     */
    private String message;

    /**
     * 业务数据载荷（失败或无返回数据时为 {@code null}）。
     */
    private T data;

    /**
     * 构造带数据载荷的成功响应。
     *
     * @param data 业务数据
     * @param <T>  数据类型
     * @return 统一成功响应
     */
    public static <T> Result<T> ok(T data) {
        return new Result<>(200, "ok", data);
    }

    /**
     * 构造无数据载荷的成功响应。
     *
     * @return 统一成功响应
     */
    public static Result<Void> ok() {
        return ok(null);
    }

    /**
     * 构造统一失败响应。
     *
     * @param code    业务错误码
     * @param message 错误提示文案
     * @param <T>     占位泛型
     * @return 统一失败响应
     */
    public static <T> Result<T> fail(int code, String message) {
        return new Result<>(code, message, null);
    }
}

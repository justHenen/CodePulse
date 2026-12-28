package com.codepulse.exception;

import com.codepulse.common.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.ArrayList;
import java.util.List;

/**
 * 全局异常处理器。
 * <p>
 * 遵循“预期业务异常友好透传、客户端入参错误精细归口 400/409、未知系统异常对内留痕对外脱敏”原则。
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /**
     * 处理自定义可预期业务异常。
     *
     * @param ex 业务异常
     * @return 对应错误码与提示信息的失败响应
     */
    @ExceptionHandler(BusinessException.class)
    public Result<Void> handleBusinessException(BusinessException ex) {
        log.warn("业务异常: code={}, message={}", ex.getCode(), ex.getMessage());
        return Result.fail(ex.getCode(), ex.getMessage());
    }

    /**
     * 处理 Bean Validation {@code @Valid} 参数校验失败异常。
     *
     * @param ex 参数校验异常
     * @return 400 失败响应
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public Result<Void> handleValidationException(MethodArgumentNotValidException ex) {
        List<String> errors = new ArrayList<>();
        for (FieldError error : ex.getBindingResult().getFieldErrors()) {
            errors.add(error.getField() + ": " + error.getDefaultMessage());
        }
        return Result.fail(400, String.join("; ", errors));
    }

    /**
     * 处理畸形 JSON 或字段类型反序列化失败异常。
     *
     * @param ex 请求体解析异常
     * @return 400 失败响应
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public Result<Void> handleMessageNotReadable(HttpMessageNotReadableException ex) {
        log.warn("请求体 JSON 解析失败: {}", ex.getMostSpecificCause().getMessage());
        return Result.fail(400, "请求体 JSON 格式错误或字段类型不合法");
    }

    /**
     * 处理必填查询参数缺失或路径参数类型不匹配异常。
     *
     * @param ex 参数绑定异常
     * @return 400 失败响应
     */
    @ExceptionHandler({MissingServletRequestParameterException.class, MethodArgumentTypeMismatchException.class})
    public Result<Void> handleBadParam(Exception ex) {
        log.warn("请求参数异常: {}", ex.getMessage());
        return Result.fail(400, "请求参数缺失或格式不正确");
    }

    /**
     * 处理数据库唯一索引并发冲突异常。
     *
     * @param ex 唯一键冲突异常
     * @return 409 冲突响应
     */
    @ExceptionHandler(DuplicateKeyException.class)
    public Result<Void> handleDuplicateKey(DuplicateKeyException ex) {
        log.warn("数据库唯一约束冲突: {}", ex.getMostSpecificCause().getMessage());
        return Result.fail(409, "目标资源已存在，请勿重复提交");
    }

    /**
     * 处理静态资源或路径不存在异常。
     *
     * @param ex 资源不存在异常
     * @return 404 失败响应
     */
    @ResponseStatus(HttpStatus.NOT_FOUND)
    @ExceptionHandler(NoResourceFoundException.class)
    public Result<Void> handleNoResourceFound(NoResourceFoundException ex) {
        log.debug("资源不存在: {}", ex.getResourcePath());
        return Result.fail(404, "资源不存在");
    }

    /**
     * 兜底处理未预期系统异常，严禁将底层堆栈与数据库结构直接暴露给调用方。
     *
     * @param ex 未知异常
     * @return 500 脱敏错误响应
     */
    @ExceptionHandler(Exception.class)
    public Result<Void> handleException(Exception ex) {
        log.error("未捕获系统异常", ex);
        return Result.fail(500, "服务器内部错误，请稍后重试");
    }
}

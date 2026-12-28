package com.codepulse.service.review;

/**
 * PR 审查大模型输出结构化 JSON 解析或必需字段校验失败异常。
 * <p>
 * 用于明确区分「模型输出不符合结构化契约」与「Tool Calling 网关/运行时异常」：
 * 纠错重试后仍失败时直接向上抛出，由上层任务编排落库 {@code FAILED} 终态，避免静默产出误导性的正常报告。
 */
public class ReviewOutputParseException extends RuntimeException {

    /**
     * 使用具体解析失败原因构造异常。
     *
     * @param message 面向日志与重试纠错提示词的明确错误原因
     */
    public ReviewOutputParseException(String message) {
        super(message);
    }

    /**
     * 使用解析失败原因与底层异常构造异常。
     *
     * @param message 面向日志与重试纠错提示词的明确错误原因
     * @param cause   底层 JSON 解析异常
     */
    public ReviewOutputParseException(String message, Throwable cause) {
        super(message, cause);
    }
}

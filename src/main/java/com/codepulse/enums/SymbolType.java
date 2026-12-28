package com.codepulse.enums;

/**
 * AST 与结构化切分产出的代码符号类型枚举（对应 {@code cp_code_symbol.symbol_type} 字段）。
 */
public enum SymbolType {

    /**
     * Java / Python / Go / TS 类或结构体声明。
     */
    CLASS,

    /**
     * 接口声明。
     */
    INTERFACE,

    /**
     * 枚举声明。
     */
    ENUM,

    /**
     * Java Record 声明。
     */
    RECORD,

    /**
     * 方法或顶层函数声明。
     */
    METHOD,

    /**
     * 构造器声明。
     */
    CONSTRUCTOR,

    /**
     * Markdown 等文档的标题章节片段。
     */
    SECTION,

    /**
     * 通用配置文件或兜底行窗口切片。
     */
    CHUNK
}

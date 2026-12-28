package com.codepulse.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * AST 解析代码符号与结构化切片实体（映射 {@code cp_code_symbol} 表）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("cp_code_symbol")
public class CodeSymbol {

    /**
     * 符号切片主键 ID。
     */
    @TableId(type = IdType.AUTO)
    private Long id;

    /**
     * 对应 Qdrant 向量 Point UUID（按仓库、版本、文件与行号稳定生成）。
     */
    private String pointId;

    /**
     * 所属仓库主键 ID（{@code cp_repo_project.id}）。
     */
    private Long repoId;

    /**
     * 所属 Commit SHA（多版本物理隔离键）。
     */
    private String commitSha;

    /**
     * 仓库内 POSIX 相对文件路径。
     */
    private String filePath;

    /**
     * 源码语言标识。
     */
    private String language;

    /**
     * 符号类型（{@code CLASS / INTERFACE / ENUM / RECORD / METHOD / CONSTRUCTOR / SECTION / CHUNK}）。
     */
    private String symbolType;

    /**
     * 短符号名称（类名、方法名或文档章节标题）。
     */
    private String symbolName;

    /**
     * 全限定符号名（如 {@code com.codepulse.service.OrderService#createOrder(OrderReq)}）。
     */
    private String qualifiedName;

    /**
     * 完整类声明或方法签名。
     */
    private String signature;

    /**
     * 注解清单（JSON 数组字符串）。
     */
    private String annotations;

    /**
     * 方法体内调用的符号清单（JSON 数组字符串）。
     */
    private String calledSymbols;

    /**
     * 起始行号（1-based，含）。
     */
    private Integer startLine;

    /**
     * 结束行号（1-based，含）。
     */
    private Integer endLine;

    /**
     * 精确行号范围对应的源码正文。
     */
    private String content;

    /**
     * 切片正文 SHA-256 摘要。
     */
    private String contentHash;

    /**
     * 入库时间。
     */
    private LocalDateTime createdAt;
}

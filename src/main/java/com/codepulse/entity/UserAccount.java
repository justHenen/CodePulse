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
 * CodePulse 平台用户账号持久化实体（映射表 {@code cp_user_account}）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("cp_user_account")
public class UserAccount {

    @TableId(type = IdType.AUTO)
    private Long id;

    /**
     * 规范化小写登录用户名（全局唯一）。
     */
    private String username;

    /**
     * 展示昵称。
     */
    private String displayName;

    /**
     * PBKDF2WithHmacSHA256 加盐密码哈希串（严禁明文存储或返回前端）。
     */
    private String passwordHash;

    /**
     * 角色（{@code USER} / {@code ADMIN}）。
     */
    private String role;

    /**
     * 账号状态（{@code ACTIVE} / {@code DISABLED}）。
     */
    private String status;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}

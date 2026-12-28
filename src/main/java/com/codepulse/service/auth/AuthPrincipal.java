package com.codepulse.service.auth;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 统一认证主体模型（将平台自身身份与外部代码托管平台解耦，便于未来接入多平台 OAuth 绑定）。
 *
 * @param userId      平台用户主键 ID
 * @param username    规范化登录用户名
 * @param displayName 展示昵称
 * @param role        用户角色（{@code USER} / {@code ADMIN}）
 * @param authChannel 认证渠道（如 {@code LOCAL_PASSWORD}，预留 {@code GITHUB_OAUTH / GITLAB_OAUTH} 扩展）
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record AuthPrincipal(
        Long userId,
        String username,
        String displayName,
        String role,
        String authChannel
) {
}

package com.codepulse.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 当前登录态与额度摘要视图（严禁包含任何密码哈希或敏感令牌）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AuthSessionVO {

    private boolean authenticated;

    private boolean authEnabled;

    private boolean allowRegister;

    private Long userId;

    private String username;

    private String displayName;

    private String role;

    private long dailyAiQuotaLimit;

    private long dailyAiQuotaUsed;

    private long dailyAiQuotaRemaining;
}

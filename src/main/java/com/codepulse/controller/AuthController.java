package com.codepulse.controller;

import com.codepulse.common.Result;
import com.codepulse.dto.AuthLoginRequest;
import com.codepulse.dto.AuthRegisterRequest;
import com.codepulse.dto.AuthSessionVO;
import com.codepulse.service.auth.AuthPrincipal;
import com.codepulse.service.auth.SessionAuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用户注册、登录、退出与当前会话态查询接口。
 */
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final SessionAuthService sessionAuthService;

    /**
     * 自助注册新账号并自动登录（下发 HttpOnly Cookie）。
     */
    @PostMapping("/register")
    public Result<AuthSessionVO> register(@Valid @RequestBody AuthRegisterRequest request,
                                          HttpServletRequest httpRequest,
                                          HttpServletResponse httpResponse) {
        String clientIp = sessionAuthService.resolveClientIp(httpRequest);
        return Result.ok(sessionAuthService.register(request, clientIp, httpResponse));
    }

    /**
     * 校验账号密码登录（下发 HttpOnly Cookie）。
     */
    @PostMapping("/login")
    public Result<AuthSessionVO> login(@Valid @RequestBody AuthLoginRequest request,
                                       HttpServletRequest httpRequest,
                                       HttpServletResponse httpResponse) {
        String clientIp = sessionAuthService.resolveClientIp(httpRequest);
        return Result.ok(sessionAuthService.login(request, clientIp, httpResponse));
    }

    /**
     * 注销当前登录会话并清除浏览器 Cookie。
     */
    @PostMapping("/logout")
    public Result<Void> logout(HttpServletRequest httpRequest, HttpServletResponse httpResponse) {
        sessionAuthService.logout(httpRequest, httpResponse);
        return Result.ok(null);
    }

    /**
     * 查询当前登录用户信息与当日 AI 调用剩余额度。
     */
    @GetMapping("/me")
    public Result<AuthSessionVO> me(HttpServletRequest httpRequest) {
        AuthPrincipal principal = sessionAuthService.resolveAuthenticatedPrincipal(httpRequest).orElse(null);
        return Result.ok(sessionAuthService.buildSessionVO(principal));
    }
}

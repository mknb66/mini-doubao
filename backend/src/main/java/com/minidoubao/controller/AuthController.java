package com.minidoubao.controller;

import com.minidoubao.common.Result;
import com.minidoubao.entity.SysUser;
import com.minidoubao.service.AuthService;
import com.minidoubao.util.JwtUtil;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.Map;

/**
 * 认证：邮箱验证码注册 + 邮箱密码登录 + 找回密码
 */
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;
    private final JwtUtil jwtUtil;

    @PostMapping("/email/register/send-code")
    public Result<Map<String, Object>> sendRegisterCode(@RequestBody Map<String, String> body, HttpServletRequest request) {
        try {
            String email = body == null ? null : body.get("email");
            authService.sendRegisterEmailCode(email, resolveClientIp(request));

            Map<String, Object> data = new HashMap<>();
            data.put("expireMinutes", 5);
            return Result.ok(data);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    @PostMapping("/email/reset/send-code")
    public Result<Map<String, Object>> sendResetCode(@RequestBody Map<String, String> body, HttpServletRequest request) {
        try {
            String email = body == null ? null : body.get("email");
            authService.sendResetEmailCode(email, resolveClientIp(request));

            Map<String, Object> data = new HashMap<>();
            data.put("expireMinutes", 5);
            return Result.ok(data);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    @PostMapping("/register")
    public Result<AuthService.LoginResult> register(@RequestBody Map<String, String> body) {
        try {
            String email = body == null ? null : body.get("email");
            String emailCode = body == null ? null : body.get("emailCode");
            String password = body == null ? null : body.get("password");
            String username = body == null ? null : body.get("username");
            AuthService.LoginResult result = authService.registerByEmailCode(email, emailCode, password, username);
            return Result.ok(result);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    @PostMapping("/password/reset")
    public Result<Void> resetPassword(@RequestBody Map<String, String> body) {
        try {
            String email = body == null ? null : body.get("email");
            String emailCode = body == null ? null : body.get("emailCode");
            String newPassword = body == null ? null : body.get("newPassword");
            authService.resetPasswordByEmailCode(email, emailCode, newPassword);
            return Result.ok();
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    @PostMapping("/login")
    public Result<AuthService.LoginResult> login(@RequestBody Map<String, String> body) {
        try {
            String email = body == null ? null : body.get("email");
            String password = body == null ? null : body.get("password");
            AuthService.LoginResult result = authService.loginByEmail(email, password);
            return Result.ok(result);
        } catch (IllegalArgumentException e) {
            return Result.fail(400, e.getMessage());
        }
    }

    @GetMapping("/me")
    public Result<AuthService.UserVo> me(@RequestHeader(value = "Authorization", required = false) String authorization) {
        if (!StringUtils.hasText(authorization) || !authorization.startsWith("Bearer ")) {
            return Result.fail(401, "未登录");
        }
        try {
            Long userId = jwtUtil.getUserId(authorization.substring(7).trim());
            SysUser user = authService.getById(userId);
            if (user == null) return Result.fail(401, "用户不存在");
            return Result.ok(AuthService.toVo(user));
        } catch (Exception e) {
            return Result.fail(401, "Token 无效");
        }
    }

    private String resolveClientIp(HttpServletRequest request) {
        String xff = request.getHeader("X-Forwarded-For");
        if (StringUtils.hasText(xff)) {
            return xff.split(",")[0].trim();
        }
        String realIp = request.getHeader("X-Real-IP");
        if (StringUtils.hasText(realIp)) return realIp.trim();
        return request.getRemoteAddr();
    }
}

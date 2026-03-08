package com.minidoubao.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.minidoubao.common.Result;
import com.minidoubao.entity.ChatMessage;
import com.minidoubao.entity.ChatSession;
import com.minidoubao.entity.SysUser;
import com.minidoubao.mapper.ChatMessageMapper;
import com.minidoubao.mapper.ChatSessionMapper;
import com.minidoubao.service.AuthService;
import com.minidoubao.service.SysUserService;
import com.minidoubao.util.JwtUtil;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 管理端：仅 ADMIN 可访问，需在请求头带 Authorization: Bearer <token>
 */
@RestController
@RequestMapping("/api/admin")
@RequiredArgsConstructor
public class AdminController {

    private final AuthService authService;
    private final SysUserService sysUserService;
    private final JwtUtil jwtUtil;
    private final ChatMessageMapper chatMessageMapper;
    private final ChatSessionMapper chatSessionMapper;

    private SysUser requireAdmin(String authorization) {
        if (!StringUtils.hasText(authorization) || !authorization.startsWith("Bearer ")) {
            throw new RuntimeException("未登录");
        }
        String token = authorization.substring(7);
        Long userId = jwtUtil.getUserId(token);
        SysUser user = authService.getById(userId);
        if (user == null || !"ADMIN".equals(user.getRole())) {
            throw new RuntimeException("无管理员权限");
        }
        return user;
    }

    /** 分页用户列表 */
    @GetMapping("/users")
    public Result<Page<SysUser>> users(
            @RequestHeader("Authorization") String authorization,
            @RequestParam(defaultValue = "1") long current,
            @RequestParam(defaultValue = "10") long size,
            @RequestParam(required = false) String phone
    ) {
        requireAdmin(authorization);
        Page<SysUser> page = sysUserService.page(new Page<>(current, size),
                new LambdaQueryWrapper<SysUser>()
                        .like(StringUtils.hasText(phone), SysUser::getPhone, phone)
                        .orderByDesc(SysUser::getCreateTime));
        // 不返回密码
        page.getRecords().forEach(u -> u.setPassword(null));
        return Result.ok(page);
    }

    /** 启用/禁用用户 */
    @PostMapping("/users/status")
    public Result<Void> setUserStatus(
            @RequestHeader("Authorization") String authorization,
            @RequestBody Map<String, Object> body
    ) {
        requireAdmin(authorization);
        Long userId = Long.valueOf(body.get("userId").toString());
        Integer status = Integer.valueOf(body.get("status").toString());
        sysUserService.updateStatus(userId, status);
        return Result.ok();
    }

    /** 简单统计：总用户数、总消耗 Token */
    @GetMapping("/stats")
    public Result<Map<String, Object>> stats(@RequestHeader("Authorization") String authorization) {
        requireAdmin(authorization);
        Map<String, Object> map = new HashMap<>();
        map.put("totalUsers", sysUserService.count());
        map.put("totalTokenSpent", sysUserService.sumTotalTokenSpent());
        return Result.ok(map);
    }

    /**
     * 对话中心：查看全站聊天记录
     */
    @GetMapping("/chat-records")
    public Result<Page<AdminChatRecordVo>> chatRecords(
            @RequestHeader("Authorization") String authorization,
            @RequestParam(defaultValue = "1") long current,
            @RequestParam(defaultValue = "20") long size,
            @RequestParam(required = false) String phone,
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) Long sessionId,
            @RequestParam(required = false) String keyword
    ) {
        requireAdmin(authorization);

        Set<Long> userIds = null;
        if (userId != null) {
            userIds = Set.of(userId);
        } else if (StringUtils.hasText(phone)) {
            List<SysUser> users = sysUserService.list(new LambdaQueryWrapper<SysUser>()
                    .like(SysUser::getPhone, phone)
                    .select(SysUser::getId));
            userIds = users.stream().map(SysUser::getId).collect(Collectors.toSet());
            if (userIds.isEmpty()) {
                return Result.ok(emptyPage(current, size));
            }
        }

        Set<Long> sessionIds = null;
        if (sessionId != null) {
            sessionIds = Set.of(sessionId);
        } else if (userIds != null) {
            List<ChatSession> sessions = chatSessionMapper.selectList(new LambdaQueryWrapper<ChatSession>()
                    .in(ChatSession::getUserId, userIds)
                    .select(ChatSession::getId));
            sessionIds = sessions.stream().map(ChatSession::getId).collect(Collectors.toSet());
            if (sessionIds.isEmpty()) {
                return Result.ok(emptyPage(current, size));
            }
        }

        LambdaQueryWrapper<ChatMessage> q = new LambdaQueryWrapper<>();
        if (sessionIds != null) {
            q.in(ChatMessage::getSessionId, sessionIds);
        }
        if (StringUtils.hasText(keyword)) {
            q.and(w -> w.like(ChatMessage::getContent, keyword)
                    .or()
                    .like(ChatMessage::getReasoningContent, keyword));
        }
        q.orderByDesc(ChatMessage::getCreateTime).orderByDesc(ChatMessage::getId);

        Page<ChatMessage> msgPage = chatMessageMapper.selectPage(new Page<>(current, size), q);
        List<ChatMessage> records = msgPage.getRecords();
        if (records.isEmpty()) {
            return Result.ok(emptyPage(current, size, msgPage.getTotal()));
        }

        Set<Long> sidSet = records.stream().map(ChatMessage::getSessionId).filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, ChatSession> sessionMap = chatSessionMapper.selectList(new LambdaQueryWrapper<ChatSession>()
                        .in(ChatSession::getId, sidSet))
                .stream()
                .collect(Collectors.toMap(ChatSession::getId, s -> s, (a, b) -> a));

        Set<Long> uidSet = sessionMap.values().stream().map(ChatSession::getUserId).filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, SysUser> userMap = uidSet.isEmpty()
                ? Collections.emptyMap()
                : sysUserService.list(new LambdaQueryWrapper<SysUser>()
                        .in(SysUser::getId, uidSet)
                        .select(SysUser::getId, SysUser::getPhone, SysUser::getUsername))
                .stream().collect(Collectors.toMap(SysUser::getId, u -> u, (a, b) -> a));

        List<AdminChatRecordVo> voList = records.stream().map(m -> {
            ChatSession s = sessionMap.get(m.getSessionId());
            SysUser u = (s == null) ? null : userMap.get(s.getUserId());

            AdminChatRecordVo vo = new AdminChatRecordVo();
            vo.setId(m.getId());
            vo.setSessionId(m.getSessionId());
            vo.setUserId(s != null ? s.getUserId() : null);
            vo.setPhone(u != null ? u.getPhone() : null);
            vo.setUsername(u != null ? u.getUsername() : null);
            vo.setSessionTitle(s != null ? s.getTitle() : null);
            vo.setRole(m.getRole());
            vo.setContent(m.getContent());
            vo.setReasoningContent(m.getReasoningContent());
            vo.setTokenUsage(m.getTokenUsage());
            vo.setCreateTime(m.getCreateTime());
            return vo;
        }).collect(Collectors.toList());

        Page<AdminChatRecordVo> voPage = new Page<>(msgPage.getCurrent(), msgPage.getSize(), msgPage.getTotal());
        voPage.setRecords(voList);
        return Result.ok(voPage);
    }

    private static Page<AdminChatRecordVo> emptyPage(long current, long size) {
        return emptyPage(current, size, 0L);
    }

    private static Page<AdminChatRecordVo> emptyPage(long current, long size, long total) {
        Page<AdminChatRecordVo> page = new Page<>(current, size, total);
        page.setRecords(Collections.emptyList());
        return page;
    }

    @Data
    public static class AdminChatRecordVo {
        private Long id;
        private Long sessionId;
        private Long userId;
        private String phone;
        private String username;
        private String sessionTitle;
        private String role;
        private String content;
        private String reasoningContent;
        private Integer tokenUsage;
        private LocalDateTime createTime;
    }
}

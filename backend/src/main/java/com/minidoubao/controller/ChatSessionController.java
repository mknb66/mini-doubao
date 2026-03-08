package com.minidoubao.controller;

import com.minidoubao.common.Result;
import com.minidoubao.entity.ChatMessage;
import com.minidoubao.entity.ChatSession;
import com.minidoubao.service.ChatService;
import com.minidoubao.util.JwtUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 会话管理：列表、新建、重命名、删除、历史消息
 */
@RestController
@RequestMapping("/api/chat/sessions")
@RequiredArgsConstructor
public class ChatSessionController {

    private final ChatService chatService;
    private final JwtUtil jwtUtil;

    private Long getUserId(String auth) {
        if (!StringUtils.hasText(auth) || !auth.startsWith("Bearer ")) {
            throw new RuntimeException("未登录");
        }
        return jwtUtil.getUserId(auth.substring(7).trim());
    }

    /** 获取会话列表 */
    @GetMapping
    public Result<List<ChatSession>> list(@RequestHeader("Authorization") String auth) {
        return Result.ok(chatService.listSessions(getUserId(auth)));
    }

    /** 创建新会话（新话题） */
    @PostMapping
    public Result<ChatSession> create(@RequestHeader("Authorization") String auth, @RequestBody(required = false) Map<String, String> body) {
        String title = body != null ? body.get("title") : "新对话";
        return Result.ok(chatService.createSession(getUserId(auth), title, "DEFAULT"));
    }

    /** 重命名会话 */
    @PutMapping("/{id}")
    public Result<Void> rename(@RequestHeader("Authorization") String auth, @PathVariable Long id, @RequestBody Map<String, String> body) {
        String title = body.get("title");
        chatService.renameSession(getUserId(auth), id, title);
        return Result.ok();
    }

    /** 删除会话 */
    @DeleteMapping("/{id}")
    public Result<Void> delete(@RequestHeader("Authorization") String auth, @PathVariable Long id) {
        chatService.deleteSession(getUserId(auth), id);
        return Result.ok();
    }

    /** 置顶/取消置顶 */
    @PostMapping("/{id}/pin")
    public Result<Void> pin(
            @RequestHeader("Authorization") String auth,
            @PathVariable Long id,
            @RequestBody Map<String, Object> body
    ) {
        Integer pinned = body == null ? 0 : Integer.valueOf(body.getOrDefault("pinned", 0).toString());
        chatService.setSessionPinned(getUserId(auth), id, pinned);
        return Result.ok();
    }

    /** 获取指定会话的消息历史 */
    @GetMapping("/{id}/messages")
    public Result<List<ChatMessage>> messages(@RequestHeader("Authorization") String auth, @PathVariable Long id, @RequestParam(defaultValue = "50") int limit) {
        return Result.ok(chatService.listMessages(getUserId(auth), id, limit));
    }
}

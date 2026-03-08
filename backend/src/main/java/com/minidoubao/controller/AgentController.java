package com.minidoubao.controller;

import com.minidoubao.common.Result;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minidoubao.entity.ChatSession;
import com.minidoubao.service.AgentChatService;
import com.minidoubao.service.ChatService;
import com.minidoubao.service.ChatStreamService;
import com.minidoubao.util.JwtUtil;
import com.minidoubao.util.TokenEstimator;
import lombok.RequiredArgsConstructor;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * Agent 对话接口
 */
@RestController
@RequestMapping("/api/agent")
@RequiredArgsConstructor
public class AgentController {

    private static final int MIN_BALANCE = 10;
    /** Agent 非流式回答输出预留 */
    private static final int OUTPUT_TOKEN_RESERVE = 800;

    private final AgentChatService agentChatService;
    private final ChatService chatService;
    private final ChatStreamService chatStreamService;
    private final JwtUtil jwtUtil;
    private final ObjectMapper objectMapper;

    private long requireUserId(String authorization) {
        if (!StringUtils.hasText(authorization) || !authorization.startsWith("Bearer ")) {
            throw new RuntimeException("未登录");
        }
        return jwtUtil.getUserId(authorization.substring(7).trim());
    }

    @PostMapping("/chat")
    public Result<AgentChatService.AgentReply> chat(@RequestHeader("Authorization") String authorization,
                                                    @RequestBody Map<String, String> body) {
        long userId = requireUserId(authorization);

        String message = body == null ? null : body.get("message");
        // 兼容一些历史调用方使用 query 字段
        if ((message == null || message.isBlank()) && body != null) {
            message = body.get("query");
        }

        Long sessionId = null;
        if (body != null && body.get("sessionId") != null) {
            try {
                sessionId = Long.valueOf(body.get("sessionId"));
            } catch (Exception ignored) {
            }
        }

        int estimatedInput = TokenEstimator.estimateTextTokens(message == null ? "" : message);
        int requiredMinBalance = Math.max(MIN_BALANCE, estimatedInput + OUTPUT_TOKEN_RESERVE);
        if (!chatStreamService.hasEnoughBalance(userId, requiredMinBalance)) {
            throw new IllegalArgumentException("Token 余额不足，至少需要 " + requiredMinBalance + " 才能发起本轮对话");
        }

        ChatSession session = (sessionId != null)
                ? chatService.requireSessionOwned(userId, sessionId)
                : chatService.getOrCreateDefaultSession(userId);

        long userMessageId = chatService.saveUserMessage(session.getId(), message);
        long assistantMessageId = chatService.createAssistantPlaceholder(session.getId());

        AgentChatService.AgentReply reply;
        try {
            reply = agentChatService.chat(message);
        } catch (Exception e) {
            String failExtra = null;
            try {
                failExtra = objectMapper.writeValueAsString(Map.of(
                        "agent", Map.of(
                                "status", "FAILED",
                                "error", String.valueOf(e.getMessage())
                        )
                ));
            } catch (Exception ignored) {
                failExtra = "{\"agent\":{\"status\":\"FAILED\"}}";
            }
            chatService.finishAssistantMessage(assistantMessageId, userId, "", "", 0, failExtra);
            throw e;
        }

        String extraInfo = null;
        try {
            extraInfo = objectMapper.writeValueAsString(Map.of(
                    "agent", Map.of(
                            "status", "SUCCESS",
                            "intent", reply.intent(),
                            "toolCalls", reply.toolCalls()
                    ),
                    "userMessageId", userMessageId
            ));
        } catch (Exception ignored) {
        }

        // 统一复用主聊天计费收尾链路（扣费/usage log/账务口径一致）
        chatStreamService.finalizeMessageBilling(
                assistantMessageId,
                userId,
                reply.answer(),
                "",
                extraInfo,
                null,
                null,
                null
        );

        return Result.ok(reply);
    }
}

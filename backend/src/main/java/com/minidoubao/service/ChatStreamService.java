package com.minidoubao.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minidoubao.entity.SysUsageLog;
import com.minidoubao.mapper.SysUsageLogMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

/**
 * 流式对话结束后的异步收尾：更新消息、扣费、记录流水（不阻塞 SSE）
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatStreamService {

    private final ChatService chatService;
    private final SysUserService sysUserService;
    private final SysUsageLogMapper sysUsageLogMapper;
    private final ObjectMapper objectMapper;

    /** 流结束后异步执行：更新消息、扣费、记录流水 */
    @Async("aiExecutor")
    public void onStreamComplete(long assistantMessageId,
                                 long userId,
                                 String content,
                                 String reasoningContent,
                                 String extraInfo,
                                 Integer usagePromptTokens,
                                 Integer usageCompletionTokens,
                                 Integer usageTotalTokens) {
        log.info("[异步收尾] 开始处理消息 ID: {}, 用户 ID: {}", assistantMessageId, userId);

        // --- 处理 <think> 标签 ---
        String finalContent = content;
        String finalReasoning = reasoningContent;

        if (content != null && content.contains("<think>")) {
            java.util.regex.Pattern pattern = java.util.regex.Pattern.compile("<think>([\\s\\S]*?)</think>");
            java.util.regex.Matcher matcher = pattern.matcher(content);
            StringBuilder extractedReasoningBuilder = new StringBuilder();

            while (matcher.find()) {
                String extracted = matcher.group(1);
                if (org.springframework.util.StringUtils.hasText(extracted)) {
                    if (extractedReasoningBuilder.length() > 0) {
                        extractedReasoningBuilder.append("\n\n");
                    }
                    extractedReasoningBuilder.append(extracted.trim());
                }
            }

            if (extractedReasoningBuilder.length() > 0 && !org.springframework.util.StringUtils.hasText(finalReasoning)) {
                finalReasoning = extractedReasoningBuilder.toString();
            }

            finalContent = content.replaceAll("<think>[\\s\\S]*?</think>", "").trim();
        }

        finalizeMessageBilling(assistantMessageId, userId, finalContent, finalReasoning, extraInfo,
                usagePromptTokens, usageCompletionTokens, usageTotalTokens);
    }

    public void finalizeMessageBilling(long assistantMessageId,
                                       long userId,
                                       String content,
                                       String reasoningContent,
                                       String extraInfo,
                                       Integer usagePromptTokens,
                                       Integer usageCompletionTokens,
                                       Integer usageTotalTokens) {
        int estimatedTokens = estimateTokenUsage(content, reasoningContent);
        int promptTokens = safeInt(usagePromptTokens);
        int completionTokens = safeInt(usageCompletionTokens);
        int usageTotal = safeInt(usageTotalTokens);
        int tokens = usageTotal > 0 ? usageTotal : (promptTokens + completionTokens > 0 ? promptTokens + completionTokens : estimatedTokens);
        String tokenSource = usageTotal > 0 || promptTokens + completionTokens > 0 ? "api_usage" : "estimated";

        boolean charged = sysUserService.reduceBalance(userId, tokens);
        if (!charged) {
            log.error("[异步收尾] 扣费失败(余额不足或并发冲突): 用户 {}, 消耗 {}", userId, tokens);
            String failExtra = mergeExtraInfo(extraInfo,
                    "{\"billing\":{\"status\":\"FAILED\",\"source\":\"" + tokenSource
                            + "\",\"tokens\":" + tokens
                            + ",\"promptTokens\":" + promptTokens
                            + ",\"completionTokens\":" + completionTokens
                            + ",\"estimatedTokens\":" + estimatedTokens + "}}");
            chatService.finishAssistantMessage(assistantMessageId, userId, content, reasoningContent, tokens, failExtra);
            return;
        }

        String successExtra = mergeExtraInfo(extraInfo,
                "{\"billing\":{\"status\":\"SUCCESS\",\"source\":\"" + tokenSource
                        + "\",\"tokens\":" + tokens
                        + ",\"promptTokens\":" + promptTokens
                        + ",\"completionTokens\":" + completionTokens
                        + ",\"estimatedTokens\":" + estimatedTokens + "}}");
        chatService.finishAssistantMessage(assistantMessageId, userId, content, reasoningContent, tokens, successExtra);

        SysUsageLog usageLog = new SysUsageLog();
        usageLog.setUserId(userId);
        usageLog.setModelName("doubao-seed-2.0-mini");
        usageLog.setTokens(tokens);
        usageLog.setType("TEXT");
        sysUsageLogMapper.insert(usageLog);

        log.info("[异步收尾] 扣费成功: 用户 {}, 消耗 {}", userId, tokens);
    }

    /** 简单估算：约 1 token ≈ 2 字符（中英混合） */
    private static int estimateTokenUsage(String content, String reasoningContent) {
        int len = 0;
        if (content != null) len += content.length();
        if (reasoningContent != null) len += reasoningContent.length();
        return Math.max(0, (len + 1) / 2);
    }

    public boolean hasEnoughBalance(Long userId, int minTokens) {
        return sysUserService.hasEnoughBalance(userId, minTokens);
    }

    private int safeInt(Integer v) {
        return v == null ? 0 : Math.max(v, 0);
    }

    private String mergeExtraInfo(String origin, String patch) {
        try {
            JsonNode originNode = parseJsonOrEmpty(origin);
            JsonNode patchNode = parseJsonOrEmpty(patch);
            com.fasterxml.jackson.databind.node.ObjectNode merged = objectMapper.createObjectNode();
            merged.setAll((com.fasterxml.jackson.databind.node.ObjectNode) originNode);
            merged.setAll((com.fasterxml.jackson.databind.node.ObjectNode) patchNode);
            return objectMapper.writeValueAsString(merged);
        } catch (Exception e) {
            log.warn("[异步收尾] 合并 extraInfo 失败，使用 patch 兜底", e);
            return (patch == null || patch.isBlank()) ? "{}" : patch;
        }
    }

    private JsonNode parseJsonOrEmpty(String raw) {
        if (raw == null || raw.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            JsonNode node = objectMapper.readTree(raw);
            if (node != null && node.isObject()) {
                return node;
            }
        } catch (Exception ignored) {
        }
        return objectMapper.createObjectNode();
    }
}

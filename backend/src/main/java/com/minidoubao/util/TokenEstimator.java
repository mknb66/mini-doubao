package com.minidoubao.util;

import org.springframework.util.StringUtils;

/**
 * 统一 Token 估算规则（粗估）
 *
 * 说明：当前采用工程近似值，保障上下文预算稳定可控：
 * - 中文/英文混合文本：约 1 token ≈ 2 字符
 * - 每条消息增加固定开销（role、结构化字段等）
 * - 图片内容按固定 token 开销估算
 */
public final class TokenEstimator {

    private static final int CHARS_PER_TOKEN = 2;
    private static final int MESSAGE_BASE_TOKENS = 6;
    private static final int IMAGE_BASE_TOKENS = 85;

    private TokenEstimator() {
    }

    /** 按字符数估算 token */
    public static int estimateTokensByChars(int chars) {
        int safeChars = Math.max(0, chars);
        return Math.max(0, (safeChars + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN);
    }

    /** 估算文本 token */
    public static int estimateTextTokens(String text) {
        if (!StringUtils.hasText(text)) return 0;
        return estimateTokensByChars(text.trim().length());
    }

    /**
     * 估算聊天消息 token
     * @param role 角色
     * @param content 文本内容
     * @param multimodalData 多模态 JSON（包含 image 项时会追加图片开销）
     */
    public static int estimateChatMessageTokens(String role, String content, String multimodalData) {
        int tokens = MESSAGE_BASE_TOKENS;
        tokens += estimateTextTokens(role);
        tokens += estimateTextTokens(content);
        tokens += estimateImageTokens(multimodalData);
        return Math.max(0, tokens);
    }

    /** 根据多模态 JSON 粗估图片 token */
    public static int estimateImageTokens(String multimodalData) {
        if (!StringUtils.hasText(multimodalData)) return 0;
        int imageCount = countOccurrences(multimodalData, "\"type\":\"image\"");
        if (imageCount <= 0) {
            imageCount = countOccurrences(multimodalData, "\"url\":");
        }
        return Math.max(0, imageCount) * IMAGE_BASE_TOKENS;
    }

    private static int countOccurrences(String source, String target) {
        if (!StringUtils.hasText(source) || !StringUtils.hasText(target)) return 0;
        int count = 0;
        int idx = 0;
        while ((idx = source.indexOf(target, idx)) >= 0) {
            count++;
            idx += target.length();
        }
        return count;
    }
}

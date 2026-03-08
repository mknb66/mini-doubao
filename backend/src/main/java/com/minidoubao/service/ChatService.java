package com.minidoubao.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minidoubao.entity.ChatMessage;
import com.minidoubao.entity.ChatSession;
import com.minidoubao.entity.KnowledgeChunk;
import com.minidoubao.entity.KnowledgeFile;
import com.minidoubao.mapper.ChatMessageMapper;
import com.minidoubao.mapper.ChatSessionMapper;
import com.minidoubao.util.TokenEstimator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 会话与消息：多会话管理、消息落库、上下文裁剪
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatService {

    private final ChatSessionMapper sessionMapper;
    private final ChatMessageMapper messageMapper;
    private final com.minidoubao.mapper.KnowledgeFileMapper knowledgeFileMapper;
    private final com.minidoubao.mapper.KnowledgeChunkMapper knowledgeChunkMapper;
    private final ChatContextCacheService chatContextCacheService;
    private final ObjectMapper objectMapper;

    @Value("${app.chat.history-fetch-limit:80}")
    private int historyFetchLimit;

    /** 获取或创建当前用户的默认会话（兼容旧逻辑） */
    @Transactional(rollbackFor = Exception.class)
    public ChatSession getOrCreateDefaultSession(Long userId) {
        LambdaQueryWrapper<ChatSession> q = new LambdaQueryWrapper<ChatSession>()
                .eq(ChatSession::getUserId, userId)
                .eq(ChatSession::getType, "DEFAULT")
                .eq(ChatSession::getIsDeleted, 0)
                .orderByDesc(ChatSession::getUpdateTime)
                .last("LIMIT 1");
        ChatSession s = sessionMapper.selectOne(q);
        if (s != null) return s;
        return createSession(userId, "新对话", "DEFAULT");
    }

    /** 会话列表：按置顶+最近更新时间排序 */
    public List<ChatSession> listSessions(Long userId) {
        return sessionMapper.selectList(new LambdaQueryWrapper<ChatSession>()
                .eq(ChatSession::getUserId, userId)
                .eq(ChatSession::getIsDeleted, 0)
                .orderByDesc(ChatSession::getIsPinned)
                .orderByDesc(ChatSession::getUpdateTime));
    }

    /** 创建新会话（新话题） */
    @Transactional(rollbackFor = Exception.class)
    public ChatSession createSession(Long userId, String title, String type) {
        ChatSession s = new ChatSession();
        s.setUserId(userId);
        s.setTitle((title == null || title.isBlank()) ? "新对话" : title.trim());
        s.setType((type == null || type.isBlank()) ? "DEFAULT" : type.trim());
        s.setIsPinned(0);
        s.setIsDeleted(0);
        sessionMapper.insert(s);
        return s;
    }

    /** 校验会话归属（防止越权） */
    public ChatSession requireSessionOwned(Long userId, Long sessionId) {
        ChatSession s = sessionMapper.selectById(sessionId);
        if (s == null || s.getIsDeleted() != null && s.getIsDeleted() == 1) {
            throw new IllegalArgumentException("会话不存在");
        }
        if (!userId.equals(s.getUserId())) {
            throw new IllegalArgumentException("无权限");
        }
        return s;
    }

    /** 重命名会话 */
    @Transactional(rollbackFor = Exception.class)
    public void renameSession(Long userId, Long sessionId, String title) {
        requireSessionOwned(userId, sessionId);
        if (title == null || title.isBlank()) throw new IllegalArgumentException("标题不能为空");
        sessionMapper.update(null, new LambdaUpdateWrapper<ChatSession>()
                .set(ChatSession::getTitle, title.trim())
                .eq(ChatSession::getId, sessionId)
                .eq(ChatSession::getUserId, userId));
    }

    /** 软删除会话 */
    @Transactional(rollbackFor = Exception.class)
    public void deleteSession(Long userId, Long sessionId) {
        requireSessionOwned(userId, sessionId);
        sessionMapper.update(null, new LambdaUpdateWrapper<ChatSession>()
                .set(ChatSession::getIsDeleted, 1)
                .eq(ChatSession::getId, sessionId)
                .eq(ChatSession::getUserId, userId));
    }

    /** 会话消息列表（正序返回） */
    public List<ChatMessage> listMessages(Long userId, Long sessionId, int limit) {
        requireSessionOwned(userId, sessionId);
        return messageMapper.selectList(new LambdaQueryWrapper<ChatMessage>()
                .eq(ChatMessage::getSessionId, sessionId)
                .orderByAsc(ChatMessage::getId)
                .last("LIMIT " + Math.max(1, limit)));
    }

    /** 写入用户消息（文本/图片），返回消息 id，同时刷新会话 update_time；如为默认标题则自动生成 */
    @Transactional(rollbackFor = Exception.class)
    public long saveUserMessage(long sessionId, String content) {
        return saveUserMessage(sessionId, content, java.util.Collections.emptyList());
    }

    /** 写入用户消息（支持图片 URL 列表） */
    @Transactional(rollbackFor = Exception.class)
    public long saveUserMessage(long sessionId, String content, List<String> imageUrls) {
        ChatMessage m = new ChatMessage();
        m.setSessionId(sessionId);
        m.setRole("user");
        m.setContent(content != null ? content : "");

        List<String> imgs = imageUrls == null ? java.util.Collections.emptyList() : imageUrls.stream()
                .filter(java.util.Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();

        if (!imgs.isEmpty()) {
            String json = imgs.stream()
                    .map(url -> "{\"type\":\"image\",\"url\":\"" + url.replace("\"", "\\\"") + "\"}")
                    .collect(Collectors.joining(",", "[", "]"));
            m.setMultimodalData(json);
            m.setMsgType(StringUtils.hasText(content) ? "MIXED" : "IMAGE");
        } else {
            m.setMsgType("TEXT");
        }

        m.setTokenUsage(0);
        messageMapper.insert(m);

        touchSession(sessionId);
        chatContextCacheService.appendMessage(m);
        if (StringUtils.hasText(content)) {
            autoTitleIfNeeded(sessionId, content);
        } else if (!imgs.isEmpty()) {
            autoTitleIfNeeded(sessionId, "图片消息");
        }
        return m.getId();
    }

    /** 自动标题：当会话标题仍为默认值时，用首条用户输入生成标题 */
    private void autoTitleIfNeeded(Long sessionId, String firstUserMessage) {
        if (sessionId == null) return;
        if (firstUserMessage == null) return;
        String trimmed = firstUserMessage.trim();
        if (trimmed.isEmpty()) return;

        ChatSession s = sessionMapper.selectById(sessionId);
        if (s == null) return;
        if (s.getTitle() == null) return;
        if (!"新对话".equals(s.getTitle().trim())) return;

        Long userCount = messageMapper.selectCount(new LambdaQueryWrapper<ChatMessage>()
                .eq(ChatMessage::getSessionId, sessionId)
                .eq(ChatMessage::getRole, "user"));
        if (userCount == null || userCount != 1L) return;

        String title = trimmed.length() > 18 ? trimmed.substring(0, 18) : trimmed;
        sessionMapper.update(null, new LambdaUpdateWrapper<ChatSession>()
                .set(ChatSession::getTitle, title)
                .eq(ChatSession::getId, sessionId));
    }

    /** 创建一条空的 assistant 消息占位，返回消息 id，同时刷新会话 update_time */
    @Transactional(rollbackFor = Exception.class)
    public long createAssistantPlaceholder(long sessionId) {
        ChatMessage m = new ChatMessage();
        m.setSessionId(sessionId);
        m.setRole("assistant");
        m.setContent("");
        m.setReasoningContent("");
        m.setMsgType("TEXT");
        m.setTokenUsage(0);
        messageMapper.insert(m);
        touchSession(sessionId);
        return m.getId();
    }

    /** 流结束后更新 assistant 消息内容与消耗，同时刷新会话 update_time */
    @Transactional(rollbackFor = Exception.class)
    public void finishAssistantMessage(long messageId, long userId, String content, String reasoningContent, int tokenUsage, String extraInfo) {
        ChatMessage m = messageMapper.selectById(messageId);
        if (m != null) {
            m.setContent(content != null ? content : "");
            m.setReasoningContent(reasoningContent != null ? reasoningContent : "");
            m.setTokenUsage(tokenUsage);
            m.setExtraInfo(sanitizeExtraInfo(extraInfo));
            messageMapper.updateById(m);
            touchSession(m.getSessionId());
            chatContextCacheService.appendMessage(m);
        }
    }

    private String sanitizeExtraInfo(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(raw);
            if (node != null && node.isObject()) {
                return objectMapper.writeValueAsString(node);
            }
        } catch (Exception e) {
            log.warn("[chat-message] extraInfo 非法 JSON，自动兜底为 {}. raw={}", raw, e);
        }
        return "{}";
    }

    /** 置顶/取消置顶会话 */
    @Transactional(rollbackFor = Exception.class)
    public void setSessionPinned(Long userId, Long sessionId, Integer pinned) {
        requireSessionOwned(userId, sessionId);
        sessionMapper.update(null, new LambdaUpdateWrapper<ChatSession>()
                .set(ChatSession::getIsPinned, pinned != null && pinned == 1 ? 1 : 0)
                .eq(ChatSession::getId, sessionId)
                .eq(ChatSession::getUserId, userId));
    }

    /**
     * RAG 检索：根据用户问题，在会话关联的知识库中检索最相关的切片
     */
    public List<KnowledgeChunk> searchRelevantChunks(Long userId, Long sessionId, String query, int topK, EmbeddingService embeddingService, MilvusService milvusService) {
        List<Long> fileIds = knowledgeFileMapper.selectList(new LambdaQueryWrapper<KnowledgeFile>()
                .eq(KnowledgeFile::getUserId, userId)
                .eq(KnowledgeFile::getSessionId, sessionId)
                .eq(KnowledgeFile::getStatus, 1))
                .stream().map(KnowledgeFile::getId).collect(Collectors.toList());

        if (fileIds.isEmpty()) return Collections.emptyList();

        List<Float> queryVector = embeddingService.embed(query);
        if (queryVector.isEmpty()) return Collections.emptyList();

        List<Long> chunkIds = milvusService.search(queryVector, topK);
        if (chunkIds.isEmpty()) return Collections.emptyList();

        List<KnowledgeChunk> chunks = knowledgeChunkMapper.selectList(new LambdaQueryWrapper<KnowledgeChunk>()
                .in(KnowledgeChunk::getId, chunkIds)
                .in(KnowledgeChunk::getFileId, fileIds));

        if (chunks.isEmpty()) return Collections.emptyList();

        java.util.Map<Long, KnowledgeChunk> chunkMap = chunks.stream()
                .collect(Collectors.toMap(KnowledgeChunk::getId, c -> c, (a, b) -> a));

        return chunkIds.stream()
                .map(chunkMap::get)
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.toList());
    }

    /** 刷新会话活跃时间 */
    private void touchSession(Long sessionId) {
        if (sessionId == null) return;
        sessionMapper.update(null, new LambdaUpdateWrapper<ChatSession>()
                .set(ChatSession::getUpdateTime, LocalDateTime.now())
                .eq(ChatSession::getId, sessionId));
    }

    /**
     * 旧接口兼容：字符预算转 token 预算（约 1 token ≈ 2 字符）
     */
    public List<ChatMessage> getWindowContext(long sessionId, int maxChars) {
        int tokenBudget = TokenEstimator.estimateTokensByChars(maxChars);
        return getWindowContextByToken(sessionId, tokenBudget, 0, 0, 0, true);
    }

    /**
     * Token 阈值滑窗裁剪（基础版）：reservedBudget 用于预留 system/rag/当前输入等非历史开销
     */
    public List<ChatMessage> getWindowContextByToken(long sessionId, int tokenBudget, int reservedBudget) {
        return getWindowContextByToken(sessionId, tokenBudget, reservedBudget, 0, 0, true);
    }

    /**
     * Token 阈值滑窗裁剪：优先保留最近消息，预算不足时丢弃较早消息，可选保留首轮锚点
     */
    public List<ChatMessage> getWindowContextByToken(long sessionId,
                                                     int tokenBudget,
                                                     int systemReserved,
                                                     int ragReserved,
                                                     int userInputReserved,
                                                     boolean keepFirstUserAnchor) {
        int safeTokenBudget = Math.max(0, tokenBudget);
        int reservedBudget = Math.max(0, systemReserved) + Math.max(0, ragReserved) + Math.max(0, userInputReserved);
        int historyBudget = Math.max(0, safeTokenBudget - reservedBudget);

        List<ChatMessage> contextAsc = chatContextCacheService.getContext(sessionId, Math.max(20, historyFetchLimit));
        java.util.Collections.reverse(contextAsc);
        List<ChatMessage> allDesc = contextAsc;
        if (allDesc.isEmpty() || historyBudget <= 0) {
            log.info("[chat-context-budget] sessionId={} originalMessages={} selectedMessages={} tokenBudget={} reserved={} historyBudget={} usedTokens={} remainingTokens={}",
                    sessionId, allDesc.size(), 0, safeTokenBudget, reservedBudget, historyBudget, 0, historyBudget);
            return new java.util.ArrayList<>();
        }

        java.util.List<ChatMessage> selected = new java.util.ArrayList<>();
        int usedHistoryTokens = 0;

        for (ChatMessage m : allDesc) {
            int msgTokens = TokenEstimator.estimateChatMessageTokens(m.getRole(), m.getContent(), m.getMultimodalData());
            if (usedHistoryTokens + msgTokens > historyBudget && !selected.isEmpty()) {
                break;
            }
            if (usedHistoryTokens + msgTokens > historyBudget) {
                continue;
            }
            selected.add(0, m);
            usedHistoryTokens += msgTokens;
        }

        if (keepFirstUserAnchor) {
            ChatMessage firstUserMsg = messageMapper.selectOne(new LambdaQueryWrapper<ChatMessage>()
                    .eq(ChatMessage::getSessionId, sessionId)
                    .eq(ChatMessage::getRole, "user")
                    .orderByAsc(ChatMessage::getId)
                    .last("LIMIT 1"));

            if (firstUserMsg != null) {
                boolean alreadyIncluded = selected.stream().anyMatch(x -> firstUserMsg.getId().equals(x.getId()));
                if (!alreadyIncluded) {
                    int anchorTokens = TokenEstimator.estimateChatMessageTokens(firstUserMsg.getRole(), firstUserMsg.getContent(), firstUserMsg.getMultimodalData());
                    while (!selected.isEmpty() && usedHistoryTokens + anchorTokens > historyBudget) {
                        ChatMessage removed = selected.remove(0);
                        usedHistoryTokens -= TokenEstimator.estimateChatMessageTokens(removed.getRole(), removed.getContent(), removed.getMultimodalData());
                    }
                    if (usedHistoryTokens + anchorTokens <= historyBudget) {
                        selected.add(0, firstUserMsg);
                        usedHistoryTokens += anchorTokens;
                    }
                }
            }
        }

        log.info("[chat-context-budget] sessionId={} originalMessages={} selectedMessages={} tokenBudget={} reserved={} historyBudget={} usedTokens={} remainingTokens={}",
                sessionId, allDesc.size(), selected.size(), safeTokenBudget, reservedBudget, historyBudget, usedHistoryTokens, Math.max(0, historyBudget - usedHistoryTokens));
        return selected;
    }

    /** 兼容旧接口：拉取会话最近 N 条消息（倒序） */
    public List<ChatMessage> getRecentMessages(long sessionId, int limit) {
        int safeLimit = Math.max(1, limit);
        List<ChatMessage> asc = chatContextCacheService.getContext(sessionId, safeLimit);
        if (asc.isEmpty()) {
            return new java.util.ArrayList<>();
        }
        java.util.Collections.reverse(asc);
        return asc;
    }

    /**
     * 获取会话关联的背景知识 (RAG 核心)
     * 策略：查找会话下已解析完成的文件，取前 N 个切片拼接为背景
     */
    public String getSessionRAGContext(Long userId, Long sessionId) {
        if (userId == null || sessionId == null) return "";

        List<Long> fileIds = knowledgeFileMapper.selectList(new LambdaQueryWrapper<KnowledgeFile>()
                        .eq(KnowledgeFile::getUserId, userId)
                        .eq(KnowledgeFile::getSessionId, sessionId)
                        .eq(KnowledgeFile::getStatus, 1))
                .stream()
                .map(KnowledgeFile::getId)
                .collect(Collectors.toList());
        if (fileIds.isEmpty()) return "";

        List<KnowledgeChunk> chunks = knowledgeChunkMapper.selectList(new LambdaQueryWrapper<KnowledgeChunk>()
                .in(KnowledgeChunk::getFileId, fileIds)
                .orderByAsc(KnowledgeChunk::getFileId)
                .orderByAsc(KnowledgeChunk::getChunkIndex)
                .last("LIMIT 20"));
        if (chunks.isEmpty()) return "";

        StringBuilder context = new StringBuilder();
        for (KnowledgeChunk chunk : chunks) {
            if (chunk.getContent() == null || chunk.getContent().isBlank()) continue;
            context.append("--- 参考资料片段 ---\n")
                    .append(chunk.getContent().trim())
                    .append("\n");
        }
        return context.toString();
    }
}

package com.minidoubao.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minidoubao.entity.ChatMessage;
import com.minidoubao.mapper.ChatMessageMapper;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 会话上下文缓存：Redis 优先，MySQL 回源，异常自动降级
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatContextCacheService {

    private final StringRedisTemplate stringRedisTemplate;
    private final ChatMessageMapper chatMessageMapper;
    private final ObjectMapper objectMapper;

    @Value("${app.chat.context-cache.max-size:50}")
    private int cacheMaxSize;

    @Value("${app.chat.context-cache.ttl-hours:24}")
    private long cacheTtlHours;

    @Value("${app.chat.context-cache.mysql-fetch-limit:80}")
    private int mysqlFetchLimit;

    public List<ChatMessage> getContext(long sessionId, int limit) {
        int safeLimit = Math.max(1, limit);
        try {
            List<ChatMessage> fromRedis = readFromRedis(sessionId, safeLimit);
            if (!fromRedis.isEmpty()) {
                log.info("[chat-context-cache] Redis命中 sessionId={} size={}", sessionId, fromRedis.size());
                return fromRedis;
            }
            log.info("[chat-context-cache] Redis未命中，回源MySQL sessionId={} limit={}", sessionId, safeLimit);
        } catch (Exception e) {
            log.warn("[chat-context-cache] Redis读取异常，降级MySQL sessionId={} err={}", sessionId, e.getMessage());
        }

        List<ChatMessage> fromDb = loadRecentFromMysql(sessionId, safeLimit);
        backfill(sessionId, fromDb);
        return fromDb;
    }

    public void appendMessage(ChatMessage message) {
        if (message == null || message.getSessionId() == null || message.getId() == null) return;
        try {
            String key = contextKey(message.getSessionId());
            removeByMessageId(key, message.getId());
            String member = objectMapper.writeValueAsString(toCacheItem(message));
            double score = resolveScore(message);
            stringRedisTemplate.opsForZSet().add(key, member, score);
            trimToMaxSize(key);
            stringRedisTemplate.expire(key, cacheTtlHours, TimeUnit.HOURS);
            log.info("[chat-context-cache] Redis写入成功 sessionId={} messageId={}", message.getSessionId(), message.getId());
        } catch (Exception e) {
            log.warn("[chat-context-cache] Redis写入失败，忽略并降级MySQL sessionId={} messageId={} err={}",
                    message.getSessionId(), message.getId(), e.getMessage());
        }
    }

    private List<ChatMessage> readFromRedis(long sessionId, int limit) {
        String key = contextKey(sessionId);
        Set<String> members = stringRedisTemplate.opsForZSet().reverseRange(key, 0, limit - 1);
        if (members == null || members.isEmpty()) {
            return Collections.emptyList();
        }

        List<ChatMessage> desc = new ArrayList<>();
        for (String member : members) {
            if (member == null || member.isBlank()) continue;
            try {
                ChatMessageCacheItem item = objectMapper.readValue(member, ChatMessageCacheItem.class);
                desc.add(fromCacheItem(item));
            } catch (Exception ignore) {
            }
        }
        if (desc.isEmpty()) {
            return Collections.emptyList();
        }
        Collections.reverse(desc);
        return desc;
    }

    private List<ChatMessage> loadRecentFromMysql(long sessionId, int limit) {
        int fetch = Math.max(1, Math.min(Math.max(limit, cacheMaxSize), mysqlFetchLimit));
        List<ChatMessage> desc = chatMessageMapper.selectList(new LambdaQueryWrapper<ChatMessage>()
                .eq(ChatMessage::getSessionId, sessionId)
                .orderByDesc(ChatMessage::getId)
                .last("LIMIT " + fetch));
        if (desc.isEmpty()) {
            return Collections.emptyList();
        }
        Collections.reverse(desc);
        return desc;
    }

    private void backfill(long sessionId, List<ChatMessage> contextAsc) {
        if (contextAsc == null || contextAsc.isEmpty()) return;
        try {
            String key = contextKey(sessionId);
            stringRedisTemplate.delete(key);
            ZSetOperations<String, String> zSet = stringRedisTemplate.opsForZSet();
            int start = Math.max(0, contextAsc.size() - Math.max(1, cacheMaxSize));
            for (int i = start; i < contextAsc.size(); i++) {
                ChatMessage message = contextAsc.get(i);
                String member = objectMapper.writeValueAsString(toCacheItem(message));
                zSet.add(key, member, resolveScore(message));
            }
            stringRedisTemplate.expire(key, cacheTtlHours, TimeUnit.HOURS);
            log.info("[chat-context-cache] 回填Redis成功 sessionId={} size={}", sessionId, contextAsc.size() - start);
        } catch (Exception e) {
            log.warn("[chat-context-cache] 回填Redis失败，已降级MySQL sessionId={} err={}", sessionId, e.getMessage());
        }
    }

    private void trimToMaxSize(String key) {
        Long size = stringRedisTemplate.opsForZSet().zCard(key);
        int max = Math.max(1, cacheMaxSize);
        if (size == null || size <= max) return;
        long removeCount = size - max;
        stringRedisTemplate.opsForZSet().removeRange(key, 0, removeCount - 1);
    }

    private void removeByMessageId(String key, Long messageId) {
        Set<String> members = stringRedisTemplate.opsForZSet().range(key, 0, -1);
        if (members == null || members.isEmpty()) return;
        for (String member : members) {
            if (member == null || member.isBlank()) continue;
            try {
                ChatMessageCacheItem item = objectMapper.readValue(member, ChatMessageCacheItem.class);
                if (Objects.equals(item.getId(), messageId)) {
                    stringRedisTemplate.opsForZSet().remove(key, member);
                }
            } catch (Exception ignore) {
            }
        }
    }

    private String contextKey(long sessionId) {
        return "chat:ctx:" + sessionId;
    }

    private double resolveScore(ChatMessage message) {
        LocalDateTime time = message.getCreateTime() != null ? message.getCreateTime() : LocalDateTime.now();
        long ms = time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        long id = message.getId() == null ? 0L : (message.getId() % 1000);
        return ms + id / 1000.0;
    }

    private ChatMessageCacheItem toCacheItem(ChatMessage message) {
        ChatMessageCacheItem item = new ChatMessageCacheItem();
        item.setId(message.getId());
        item.setSessionId(message.getSessionId());
        item.setRole(message.getRole());
        item.setContent(message.getContent());
        item.setReasoningContent(message.getReasoningContent());
        item.setMsgType(message.getMsgType());
        item.setMultimodalData(message.getMultimodalData());
        item.setTokenUsage(message.getTokenUsage());
        item.setCreateTime(message.getCreateTime());
        return item;
    }

    private ChatMessage fromCacheItem(ChatMessageCacheItem item) {
        ChatMessage m = new ChatMessage();
        m.setId(item.getId());
        m.setSessionId(item.getSessionId());
        m.setRole(item.getRole());
        m.setContent(item.getContent());
        m.setReasoningContent(item.getReasoningContent());
        m.setMsgType(item.getMsgType());
        m.setMultimodalData(item.getMultimodalData());
        m.setTokenUsage(item.getTokenUsage() == null ? 0 : item.getTokenUsage());
        m.setCreateTime(item.getCreateTime());
        return m;
    }

    @Data
    private static class ChatMessageCacheItem {
        private Long id;
        private Long sessionId;
        private String role;
        private String content;
        private String reasoningContent;
        private String msgType;
        private String multimodalData;
        private Integer tokenUsage;
        private LocalDateTime createTime;
    }
}

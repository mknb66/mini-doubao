package com.minidoubao.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minidoubao.common.Result;
import com.minidoubao.entity.ChatMessage;
import com.minidoubao.entity.ChatSession;
import com.minidoubao.entity.KnowledgeChunk;
import com.minidoubao.service.ChatService;
import com.minidoubao.service.ChatStreamService;
import com.minidoubao.service.EmbeddingService;
import com.minidoubao.service.MilvusService;
import com.minidoubao.service.MinioService;
import com.minidoubao.util.JwtUtil;
import com.minidoubao.util.TokenEstimator;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * 深度思考流式对话：预存用户消息、SSE 推流、流结束异步扣费落库
 * 对齐 Ark Responses API（适配 doubao-seed-2-0-mini）
 */
@RestController
@RequestMapping("/api/chat")
@RequiredArgsConstructor
public class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);
    private static final int MIN_BALANCE = 10;
    /** 预留输出 Token，防止仅按输入校验导致收尾扣费失败 */
    private static final int OUTPUT_TOKEN_RESERVE = 1200;
    private static final long STREAM_SSE_TIMEOUT_MS = 120_000L;
    private static final long DEFAULT_MODEL_API_TIMEOUT_SEC = 90L;
    private static final AtomicLong STREAM_TIMEOUT_COUNT = new AtomicLong(0);
    private static final AtomicLong STREAM_REJECTED_COUNT = new AtomicLong(0);

    private final JwtUtil jwtUtil;
    private final ChatService chatService;
    private final ChatStreamService chatStreamService;
    private final EmbeddingService embeddingService;
    private final MilvusService milvusService;
    private final MinioService minioService;
    private final ObjectMapper objectMapper;
    @Qualifier("modelStreamExecutor")
    private final ThreadPoolTaskExecutor modelStreamExecutor;

    @Value("${spring.ai.openai.base-url}")
    private String openaiBaseUrl;

    @Value("${spring.ai.openai.api-key}")
    private String openaiApiKey;

    @Value("${spring.ai.openai.chat.options.model}")
    private String chatModel;

    @Value("${app.ai.stream.api-timeout-seconds:90}")
    private long streamApiTimeoutSeconds;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    /** 解析当前用户 ID，无效则抛异常 */
    private long requireUserId(String authorization) {
        if (!StringUtils.hasText(authorization) || !authorization.startsWith("Bearer ")) {
            throw new RuntimeException("未登录");
        }
        return jwtUtil.getUserId(authorization.substring(7).trim());
    }

    /** 获取会话历史（最近若干条），供前端展示或后续扩展上下文 */
    @GetMapping("/sessions/current/messages")
    public Result<List<ChatMessage>> getCurrentMessages(@RequestHeader("Authorization") String authorization) {
        long userId = requireUserId(authorization);
        ChatSession session = chatService.getOrCreateDefaultSession(userId);
        List<ChatMessage> list = chatService.getRecentMessages(session.getId(), 50);
        Collections.reverse(list); // 按时间正序
        return Result.ok(list);
    }

    /** 流式对话：Body 传 message/imageUrls/sessionId/deepThinking，SSE 推送 content/reasoning */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(
            @RequestHeader("Authorization") String authorization,
            @RequestBody Map<String, Object> body
    ) {
        long userId = requireUserId(authorization);

        String message = body != null && body.get("message") != null
                ? String.valueOf(body.get("message"))
                : null;
        List<String> imageUrls = extractImageUrlsFromBody(body);
        if (!StringUtils.hasText(message) && imageUrls.isEmpty()) {
            throw new IllegalArgumentException("message 和 imageUrls 不能同时为空");
        }


        Long sessionId = null;
        if (body != null && body.get("sessionId") != null) {
            try {
                sessionId = Long.valueOf(String.valueOf(body.get("sessionId")));
            } catch (NumberFormatException ignored) {
            }
        }

        ChatSession session = (sessionId != null)
                ? chatService.requireSessionOwned(userId, sessionId)
                : chatService.getOrCreateDefaultSession(userId);

        boolean deepThinking = true;
        if (body != null && body.get("deepThinking") != null) {
            deepThinking = Boolean.parseBoolean(String.valueOf(body.get("deepThinking")));
        }

        chatService.saveUserMessage(session.getId(), message, imageUrls);
        long assistantMessageId = chatService.createAssistantPlaceholder(session.getId());

        // 1. RAG 检索（仅在有文本问题时启用）
        List<KnowledgeChunk> chunks = StringUtils.hasText(message)
                ? chatService.searchRelevantChunks(userId, session.getId(), message, 5, embeddingService, milvusService)
                : Collections.emptyList();
        String ragMetadata = null;

        // 2. 先准备 system 与 RAG 文本，计算预算后再组装 input
        List<Map<String, Object>> input = new ArrayList<>();

        String ragSystemText = null;
        if (!chunks.isEmpty()) {
            StringBuilder contextBuilder = new StringBuilder("你是一个豆包 AI 助手。以下是与用户问题相关的参考资料，请优先根据这些资料进行回答，并保持语气专业。如果资料中没有相关信息，请告知用户。\n\n");
            for (KnowledgeChunk chunk : chunks) {
                contextBuilder.append("--- 参考资料片段 ---\n").append(chunk.getContent()).append("\n");
            }
            ragSystemText = contextBuilder.toString();
            ragMetadata = chunks.stream().map(c -> String.valueOf(c.getId())).collect(Collectors.joining(","));
        }

        String thinkingSystemText = !deepThinking
                ? "用户已关闭深度思考模式。请直接给出简洁答案，不要输出推理过程、不要输出 <think> 标签内容。"
                : "用户已开启深度思考模式。请先给出思考摘要，再给出最终答案。";

        final int tokenBudget = 1800;
        int systemReserved = TokenEstimator.estimateTextTokens(thinkingSystemText);
        int ragReserved = ragSystemText != null ? TokenEstimator.estimateTextTokens(ragSystemText) : 0;
        // 当前实现中，用户消息已先落库并会进入 history，因此避免重复预留
        int userInputReserved = 0;

        List<ChatMessage> history = chatService.getWindowContextByToken(
                session.getId(),
                tokenBudget,
                systemReserved,
                ragReserved,
                userInputReserved,
                true
        );

        int historyEstimatedTokens = history.stream()
                .mapToInt(m -> TokenEstimator.estimateChatMessageTokens(m.getRole(), m.getContent(), m.getMultimodalData()))
                .sum();
        int reservedTotal = systemReserved + ragReserved + userInputReserved;
        log.info("[chat-context-budget] sessionId={} tokenBudget={} reserved(system={},rag={},input={}) historyEstimatedTokens={} historyMessages={} remaining={}",
                session.getId(), tokenBudget, systemReserved, ragReserved, userInputReserved,
                historyEstimatedTokens, history.size(), Math.max(0, tokenBudget - reservedTotal - historyEstimatedTokens));

        if (ragSystemText != null) {
            input.add(responseInputMessage("system", ragSystemText, true, Collections.emptyList()));
        }
        input.add(responseInputMessage("system", thinkingSystemText, true, Collections.emptyList()));
        for (ChatMessage m : history) {
            String role = "user".equalsIgnoreCase(m.getRole()) ? "user" : "assistant";
            boolean userRole = "user".equals(role) || "system".equals(role);
            List<String> msgImages = extractImageUrlsFromMultimodal(m.getMultimodalData());
            String msgText = m.getContent();
            if (!StringUtils.hasText(msgText) && msgImages.isEmpty()) {
                continue;
            }
            input.add(responseInputMessage(role, msgText, userRole, msgImages));
        }

        int finalInputEstimatedTokens = input.stream().mapToInt(item -> {
            Object roleObj = item.get("role");
            String role = roleObj == null ? "user" : String.valueOf(roleObj);
            Object contentObj = item.get("content");
            int t = 0;
            if (contentObj instanceof List<?> list) {
                StringBuilder txt = new StringBuilder();
                int imageCount = 0;
                for (Object p : list) {
                    if (p instanceof Map<?, ?> part) {
                        String type = String.valueOf(part.get("type"));
                        if ("input_text".equals(type) || "text".equals(type)) {
                            Object text = part.get("text");
                            if (text != null) txt.append(String.valueOf(text));
                        } else if ("input_image".equals(type)) {
                            imageCount++;
                        }
                    }
                }
                t += TokenEstimator.estimateChatMessageTokens(role, txt.toString(), null);
                t += imageCount * 85;
            }
            return t;
        }).sum();
        log.info("[chat-context-budget-final] sessionId={} tokenBudget={} finalInputEstimatedTokens={} overflow={}",
                session.getId(), tokenBudget, finalInputEstimatedTokens, Math.max(0, finalInputEstimatedTokens - tokenBudget));

        int requiredMinBalance = Math.max(MIN_BALANCE, finalInputEstimatedTokens + OUTPUT_TOKEN_RESERVE);
        if (!chatStreamService.hasEnoughBalance(userId, requiredMinBalance)) {
            log.warn("[chat/stream] 余额不足，拒绝请求。userId={} requiredMinBalance={} finalInputEstimatedTokens={} outputReserve={}",
                    userId, requiredMinBalance, finalInputEstimatedTokens, OUTPUT_TOKEN_RESERVE);
            throw new IllegalArgumentException("Token 余额不足，至少需要 " + requiredMinBalance + " 才能发起本轮对话");
        }

        SseEmitter emitter = new SseEmitter(STREAM_SSE_TIMEOUT_MS);
        StringBuilder contentBuilder = new StringBuilder();
        StringBuilder reasoningBuilder = new StringBuilder();

        final String finalRagMetadata = ragMetadata;
        final boolean finalDeepThinking = deepThinking;

        logStreamExecutorMetrics("submit");
        try {
            modelStreamExecutor.execute(() ->
                    streamByResponsesApi(input, emitter, contentBuilder, reasoningBuilder, finalDeepThinking, assistantMessageId, userId, finalRagMetadata)
            );
        } catch (RejectedExecutionException rex) {
            long rejected = STREAM_REJECTED_COUNT.incrementAndGet();
            log.warn("[chat/stream] model-stream 线程池饱和，拒绝本次请求。rejectedCount={} msg={}", rejected, rex.getMessage());
            sendFriendlyErrorAndComplete(emitter, "当前模型服务繁忙，请稍后重试");
        }

        return emitter;
    }

    @PostMapping(value = "/upload-image", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<Map<String, String>> uploadImage(
            @RequestHeader("Authorization") String authorization,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "sessionId", required = false) Long sessionId
    ) {
        long userId = requireUserId(authorization);
        Long sid = sessionId;
        if (sid != null) {
            chatService.requireSessionOwned(userId, sid);
        } else {
            sid = chatService.getOrCreateDefaultSession(userId).getId();
        }

        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("图片不能为空");
        }
        String ct = file.getContentType();
        if (!StringUtils.hasText(ct) || !ct.toLowerCase().startsWith("image/")) {
            throw new IllegalArgumentException("仅支持图片文件");
        }

        String url = minioService.upload(userId, sid, file);
        Map<String, String> data = new HashMap<>();
        data.put("url", url);
        return Result.ok(data);
    }

    private List<String> extractImageUrlsFromBody(Map<String, Object> body) {
        if (body == null) return Collections.emptyList();
        Object raw = body.get("imageUrls");
        if (!(raw instanceof List<?> list)) return Collections.emptyList();
        return list.stream()
                .map(String::valueOf)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .limit(6)
                .collect(Collectors.toList());
    }

    private List<String> extractImageUrlsFromMultimodal(String multimodalData) {
        if (!StringUtils.hasText(multimodalData)) return Collections.emptyList();
        try {
            JsonNode arr = objectMapper.readTree(multimodalData);
            if (!arr.isArray()) return Collections.emptyList();
            List<String> urls = new ArrayList<>();
            for (JsonNode node : arr) {
                String url = node.path("url").asText("").trim();
                if (!url.isEmpty()) urls.add(url);
            }
            return urls;
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private Map<String, Object> responseInputMessage(String role, String text, boolean asInputText, List<String> imageUrls) {
        Map<String, Object> msg = new HashMap<>();
        msg.put("type", "message");
        msg.put("role", role);

        List<Map<String, Object>> content = new ArrayList<>();

        // Ark 兼容：使用 input_text/input_image；且 text 不能为空（image-only 也要提供兜底文本）
        String safeText = text == null ? "" : text.trim();
        if (!StringUtils.hasText(safeText) && imageUrls != null && !imageUrls.isEmpty()) {
            safeText = "请结合用户上传图片进行分析并回答。";
        }

        Map<String, Object> textPart = new HashMap<>();
        textPart.put("type", "input_text");
        textPart.put("text", safeText);
        content.add(textPart);

        if (imageUrls != null && !imageUrls.isEmpty()) {
            for (String url : imageUrls) {
                if (!StringUtils.hasText(url)) continue;
                Map<String, Object> imagePart = new HashMap<>();
                imagePart.put("type", "input_image");
                imagePart.put("image_url", url.trim());
                content.add(imagePart);
            }
        }

        msg.put("content", content);
        msg.put("status", "completed");
        return msg;
    }

    private void streamByResponsesApi(
            List<Map<String, Object>> input,
            SseEmitter emitter,
            StringBuilder contentBuilder,
            StringBuilder reasoningBuilder,
            boolean deepThinking,
            long assistantMessageId,
            long userId,
            String ragMetadata
    ) {
        long start = System.currentTimeMillis();
        try {
            final UsageCounter usageCounter = new UsageCounter();
            String endpoint = openaiBaseUrl.endsWith("/") ? openaiBaseUrl + "responses" : openaiBaseUrl + "/responses";

            Map<String, Object> payload = new HashMap<>();
            payload.put("model", chatModel);
            payload.put("stream", true);
            payload.put("input", input);

            String body = objectMapper.writeValueAsString(payload);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(resolveStreamApiTimeout())
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + openaiApiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<InputStream> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                String err = new String(resp.body().readAllBytes(), StandardCharsets.UTF_8);

                if (resp.statusCode() == 400) {
                    log.warn("[chat/stream] 结构化 input 失败(HTTP 400)，回退纯文本 input 重试。err={}", err);
                    resp = retryWithPlainInput(endpoint, input);
                } else {
                    throw new RuntimeException("调用 Responses API 失败: HTTP " + resp.statusCode() + " - " + err);
                }

                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    String err2 = new String(resp.body().readAllBytes(), StandardCharsets.UTF_8);
                    throw new RuntimeException("调用 Responses API 失败(含回退重试): HTTP " + resp.statusCode() + " - " + err2);
                }
            }

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.startsWith("data:")) continue;
                    String data = line.substring(5).trim();
                    if ("[DONE]".equals(data)) break;
                    if (!StringUtils.hasText(data)) continue;

                    JsonNode node;
                    try {
                        node = objectMapper.readTree(data);
                    } catch (Exception ignore) {
                        continue;
                    }

                    String type = node.path("type").asText("");
                    String delta = node.path("delta").asText("");
                    if (!StringUtils.hasText(delta)) {
                        delta = node.path("text").asText("");
                    }

                    collectUsage(node, usageCounter);

                    if (type.contains("summary_text.delta")) {
                        if (deepThinking && StringUtils.hasText(delta)) {
                            reasoningBuilder.append(delta);
                            emitter.send(SseEmitter.event().name("reasoning").data(delta));
                        }
                    } else if (type.contains("output_text.delta")) {
                        if (StringUtils.hasText(delta)) {
                            contentBuilder.append(delta);
                            emitter.send(SseEmitter.event().name("content").data(delta));
                        }
                    }
                }
            }

            emitter.send(SseEmitter.event().name("done").data("{}"));
            emitter.complete();

            String extraInfo = buildExtraInfo(ragMetadata, usageCounter);
            chatStreamService.onStreamComplete(
                    assistantMessageId,
                    userId,
                    contentBuilder.toString(),
                    reasoningBuilder.toString(),
                    extraInfo,
                    usageCounter.promptTokens,
                    usageCounter.completionTokens,
                    usageCounter.totalTokens
            );
            log.info("[chat/stream] 流式调用完成，costMs={} usage(prompt={},completion={},total={})",
                    System.currentTimeMillis() - start,
                    usageCounter.promptTokens,
                    usageCounter.completionTokens,
                    usageCounter.totalTokens);
        } catch (java.net.http.HttpTimeoutException timeoutEx) {
            long timeoutCount = STREAM_TIMEOUT_COUNT.incrementAndGet();
            log.warn("[chat/stream] 下游模型调用超时 timeoutCount={} timeout={}s", timeoutCount, resolveStreamApiTimeout().toSeconds());
            sendFriendlyErrorAndComplete(emitter, "模型响应超时，请稍后重试");
        } catch (Exception e) {
            log.error("[chat/stream] Responses 流错误", e);
            sendFriendlyErrorAndComplete(emitter, "模型服务暂时不可用，请稍后重试");
        } finally {
            logStreamExecutorMetrics("finish");
        }
    }

    private void collectUsage(JsonNode node, UsageCounter counter) {
        JsonNode usage = node.path("usage");
        if (usage.isMissingNode() || usage.isNull()) {
            return;
        }

        int prompt = readInt(usage, "prompt_tokens", "input_tokens");
        int completion = readInt(usage, "completion_tokens", "output_tokens");
        int total = readInt(usage, "total_tokens", "tokens");

        if (prompt > 0) {
            counter.promptTokens = prompt;
        }
        if (completion > 0) {
            counter.completionTokens = completion;
        }
        if (total > 0) {
            counter.totalTokens = total;
        } else if (counter.promptTokens > 0 || counter.completionTokens > 0) {
            counter.totalTokens = counter.promptTokens + counter.completionTokens;
        }
    }

    private int readInt(JsonNode node, String... names) {
        for (String name : names) {
            JsonNode child = node.path(name);
            if (!child.isMissingNode() && !child.isNull() && child.isNumber()) {
                return child.asInt();
            }
        }
        return 0;
    }

    private String buildExtraInfo(String ragMetadata, UsageCounter usageCounter) {
        String ragPart = ragMetadata == null
                ? "\"rag\":{\"enabled\":false}"
                : "\"rag\":{\"enabled\":true,\"chunkIds\":[" + ragMetadata + "]}";

        String usagePart = "\"billing\":{\"source\":\"api_usage\",\"promptTokens\":" + usageCounter.promptTokens
                + ",\"completionTokens\":" + usageCounter.completionTokens
                + ",\"totalTokens\":" + usageCounter.totalTokens + "}";

        return "{" + ragPart + "," + usagePart + "}";
    }

    private HttpResponse<InputStream> retryWithPlainInput(String endpoint, List<Map<String, Object>> input) throws Exception {
        String plainPrompt = buildPlainPromptFromInput(input);

        Map<String, Object> payload = new HashMap<>();
        payload.put("model", chatModel);
        payload.put("stream", true);
        payload.put("input", plainPrompt);

        String body = objectMapper.writeValueAsString(payload);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(resolveStreamApiTimeout())
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + openaiApiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();

        return httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
    }

    private Duration resolveStreamApiTimeout() {
        long configured = streamApiTimeoutSeconds > 0 ? streamApiTimeoutSeconds : DEFAULT_MODEL_API_TIMEOUT_SEC;
        return Duration.ofSeconds(configured);
    }

    private void sendFriendlyErrorAndComplete(SseEmitter emitter, String message) {
        try {
            emitter.send(SseEmitter.event().name("error").data(message));
        } catch (IOException ignored) {
        }
        emitter.complete();
    }

    private void logStreamExecutorMetrics(String phase) {
        ThreadPoolExecutor executor = modelStreamExecutor.getThreadPoolExecutor();
        if (executor == null) {
            log.info("[chat/stream] phase={} pool=model-stream unavailable", phase);
            return;
        }
        log.info(
                "[chat/stream] phase={} pool=model-stream active={} poolSize={} queueSize={} remainingQueue={} completed={} taskCount={} timeoutCount={} rejectedCount={}",
                phase,
                executor.getActiveCount(),
                executor.getPoolSize(),
                executor.getQueue().size(),
                executor.getQueue().remainingCapacity(),
                executor.getCompletedTaskCount(),
                executor.getTaskCount(),
                STREAM_TIMEOUT_COUNT.get(),
                STREAM_REJECTED_COUNT.get()
        );
    }

    private String buildPlainPromptFromInput(List<Map<String, Object>> input) {
        if (input == null || input.isEmpty()) return "";

        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> item : input) {
            if (item == null) continue;
            String role = String.valueOf(item.getOrDefault("role", "user"));

            Object contentObj = item.get("content");
            if (!(contentObj instanceof List<?> contentList)) continue;

            StringBuilder one = new StringBuilder();
            for (Object partObj : contentList) {
                if (!(partObj instanceof Map<?, ?> part)) continue;
                String type = String.valueOf(part.get("type"));
                if ("input_text".equals(type) || "text".equals(type)) {
                    Object text = part.get("text");
                    if (text != null && StringUtils.hasText(String.valueOf(text))) {
                        one.append(String.valueOf(text).trim()).append("\n");
                    }
                } else if ("input_image".equals(type)) {
                    Object imageUrl = part.get("image_url");
                    if (imageUrl != null && StringUtils.hasText(String.valueOf(imageUrl))) {
                        one.append("[图片]").append(String.valueOf(imageUrl).trim()).append("\n");
                    }
                } else if ("image_url".equals(type)) {
                    Object imageUrlObj = part.get("image_url");
                    String imageUrl = null;
                    if (imageUrlObj instanceof Map<?, ?> m) {
                        Object url = m.get("url");
                        if (url != null) imageUrl = String.valueOf(url);
                    } else if (imageUrlObj != null) {
                        imageUrl = String.valueOf(imageUrlObj);
                    }
                    if (StringUtils.hasText(imageUrl)) {
                        one.append("[图片]").append(imageUrl.trim()).append("\n");
                    }
                }
            }

            String merged = one.toString().trim();
            if (!merged.isEmpty()) {
                sb.append("[").append(role).append("] ").append(merged).append("\n\n");
            }
        }

        return sb.toString().trim();
    }

    private static class UsageCounter {
        int promptTokens;
        int completionTokens;
        int totalTokens;
    }
}


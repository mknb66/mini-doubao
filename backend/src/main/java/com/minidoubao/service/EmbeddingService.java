package com.minidoubao.service;

import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 调用火山引擎 Ark 的 Embedding 接口（当前使用 multimodal 路径，文本按 type=text 传入）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EmbeddingService {

    private static final int MAX_RETRIES = 4;
    private static final long INITIAL_BACKOFF_MS = 1000L;
    private static final long BETWEEN_ITEMS_DELAY_MS = 1200L;

    private final WebClient.Builder webClientBuilder;

    @Value("${spring.ai.openai.base-url}")
    private String baseUrl;

    @Value("${spring.ai.openai.api-key}")
    private String apiKey;

    @Value("${spring.ai.openai.embedding.options.model}")
    private String model;

    public List<Float> embed(String input) {
        if (input == null) input = "";
        EmbeddingResponse resp = request(Collections.singletonList(input));
        if (resp == null || resp.data == null || resp.data.embedding == null) {
            return Collections.emptyList();
        }
        return resp.data.embedding;
    }

    /**
     * 串行逐条向量化：降低并发冲击，提升限流场景下成功率。
     */
    public List<List<Float>> embedBatch(List<String> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return Collections.emptyList();
        }

        List<List<Float>> result = new ArrayList<>(inputs.size());
        for (int i = 0; i < inputs.size(); i++) {
            String item = inputs.get(i);
            result.add(embed(item));
            if (i < inputs.size() - 1) {
                sleep(BETWEEN_ITEMS_DELAY_MS);
            }
        }
        return result;
    }

    private EmbeddingResponse request(List<String> inputs) {
        WebClient client = webClientBuilder
                .baseUrl(trimTrailingSlash(baseUrl))
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();

        EmbeddingRequest req = new EmbeddingRequest();
        req.model = model;
        req.input = toMultimodalTextItems(inputs);

        for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
            try {
                // Doubao-embedding-vision 接入点：POST /embeddings/multimodal
                return client.post()
                        .uri("/embeddings/multimodal")
                        .bodyValue(req)
                        .retrieve()
                        .bodyToMono(EmbeddingResponse.class)
                        .block();
            } catch (WebClientResponseException.TooManyRequests e) {
                if (attempt >= MAX_RETRIES) {
                    log.error("[Embedding] 调用失败(429)，重试已耗尽，attempt={}", attempt, e);
                    throw new RuntimeException("Embedding 调用失败: " + e.getMessage(), e);
                }
                long backoff = INITIAL_BACKOFF_MS * (1L << (attempt - 1));
                log.warn("[Embedding] 触发限流 429，准备重试，第 {}/{} 次，{}ms 后重试", attempt, MAX_RETRIES, backoff);
                sleep(backoff);
            } catch (Exception e) {
                log.error("[Embedding] 调用失败", e);
                throw new RuntimeException("Embedding 调用失败: " + e.getMessage(), e);
            }
        }

        throw new RuntimeException("Embedding 调用失败: 未知错误");
    }

    private static List<InputItem> toMultimodalTextItems(List<String> texts) {
        List<InputItem> items = new ArrayList<>();
        for (String t : texts) {
            InputItem item = new InputItem();
            item.type = "text";
            item.text = (t == null ? "" : t);
            items.add(item);
        }
        return items;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Embedding 重试被中断", e);
        }
    }

    private static String trimTrailingSlash(String s) {
        if (s == null) return "";
        if (s.endsWith("/")) return s.substring(0, s.length() - 1);
        return s;
    }

    @Data
    static class EmbeddingRequest {
        private String model;
        private List<InputItem> input;
    }

    @Data
    static class InputItem {
        private String type;
        private String text;
    }

    @Data
    static class EmbeddingResponse {
        private EmbeddingData data;
    }

    @Data
    static class EmbeddingData {
        private List<Float> embedding;
    }
}

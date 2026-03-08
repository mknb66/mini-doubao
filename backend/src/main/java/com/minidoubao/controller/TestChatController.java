package com.minidoubao.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.MediaType;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;

/**
 * 豆包连通性测试：流式对话接口。
 * 使用 Spring AI ChatClient 调用火山引擎豆包，以流式方式返回文本。
 */
@RestController
@RequestMapping("/api/test")
public class TestChatController {

    private static final Logger log = LoggerFactory.getLogger(TestChatController.class);

    private final ChatClient chatClient;

    public TestChatController(ChatClient.Builder chatClientBuilder) {
        this.chatClient = chatClientBuilder.build();
    }

    /**
     * 流式对话接口。
     * 内部使用 Flux&lt;String&gt; 从 ChatClient 获取流，通过 SseEmitter 推送给前端，实现打字机效果。
     *
     * @param message 用户输入内容
     * @return SseEmitter，按 SSE 格式推送文本片段（前端需解析 data: xxx）
     */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestParam String message) {
        SseEmitter emitter = new SseEmitter(120_000L);

        log.info("[豆包流式] 请求 message={}", message);

        // 用于在日志中拼出完整回复，便于排查
        AtomicReference<StringBuilder> fullReply = new AtomicReference<>(new StringBuilder());

        // 调用豆包流式接口，得到 Flux<String>
        Flux<String> flux = chatClient.prompt()
                .user(message)
                .stream()
                .content();

        // 将 Flux 的每个片段通过 SSE 推送给前端，并打日志
        flux.subscribe(
                chunk -> {
                    fullReply.get().append(chunk);
                    log.debug("[豆包流式] chunk: {}", chunk);
                    try {
                        emitter.send(chunk);
                    } catch (IOException e) {
                        emitter.completeWithError(e);
                    }
                },
                err -> {
                    log.error("[豆包流式] 流错误", err);
                    emitter.completeWithError(err);
                },
                () -> {
                    String reply = fullReply.get().toString();
                    log.info("[豆包流式] 完整回复 ({} 字): {}", reply.length(), reply.isEmpty() ? "(空)" : reply);
                    emitter.complete();
                }
        );

        return emitter;
    }
}

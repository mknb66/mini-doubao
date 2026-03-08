package com.minidoubao.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Agent 闭环服务：模型决策 -> 工具选择 -> 参数解析 -> 本地执行 -> 结果回填 -> 最终回答
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentChatService {

    private final AgentToolsService agentToolsService;
    private final ChatClient.Builder chatClientBuilder;
    private final ObjectMapper objectMapper;

    public AgentReply chat(String userInput) {
        if (!StringUtils.hasText(userInput)) {
            throw new IllegalArgumentException("message 不能为空");
        }

        ChatClient chatClient = chatClientBuilder.build();

        ToolDecision decision = modelDecideTool(chatClient, userInput);
        List<AgentToolsService.ToolCallRecord> toolCalls = new ArrayList<>();

        if (decision.useTool() && StringUtils.hasText(decision.toolName())) {
            AgentToolsService.ToolCallRecord record = agentToolsService.executeTool(decision.toolName(), decision.args());
            toolCalls.add(record);
        }

        String finalAnswer = buildFinalAnswer(chatClient, userInput, decision, toolCalls);
        String intent = toIntent(decision.toolName());
        String toolResult = toolCalls.isEmpty() ? null : toolCalls.get(toolCalls.size() - 1).result();

        return new AgentReply(intent, toolResult, finalAnswer, toolCalls);
    }

    private ToolDecision modelDecideTool(ChatClient chatClient, String userInput) {
        String toolSchemas = buildToolSchemasPrompt(agentToolsService.getToolSchemas());

        String decidePrompt = "你是一个 Agent 的工具决策器。请根据用户问题决定是否调用工具。\n"
                + "可用工具如下：\n" + toolSchemas + "\n\n"
                + "输出要求（必须严格 JSON，不要 markdown）：\n"
                + "{\n"
                + "  \"useTool\": true/false,\n"
                + "  \"toolName\": \"queryWeather\" 或 \"webSearch\" 或 \"\",\n"
                + "  \"args\": {工具参数对象},\n"
                + "  \"reason\": \"简短解释\"\n"
                + "}\n"
                + "如果不需要工具，toolName 置空，args 置空对象。\n"
                + "用户问题：" + userInput;

        try {
            String raw = chatClient.prompt()
                    .system("你是严谨的函数调用决策器。只输出 JSON。")
                    .user(decidePrompt)
                    .call()
                    .content();

            JsonNode node = objectMapper.readTree(extractJson(raw));
            boolean useTool = node.path("useTool").asBoolean(false);
            String toolName = node.path("toolName").asText("").trim();
            Map<String, Object> args = agentToolsService.parseArgsFromJsonNode(node.path("args"));
            String reason = node.path("reason").asText("");

            if (!useTool || !StringUtils.hasText(toolName)) {
                return new ToolDecision(false, "", Map.of(), reason);
            }
            return new ToolDecision(true, toolName, args, reason);
        } catch (Exception e) {
            log.warn("[Agent] 模型工具决策解析失败，降级直答", e);
            return new ToolDecision(false, "", Map.of(), "模型决策解析失败，降级直答");
        }
    }

    private String buildFinalAnswer(ChatClient chatClient,
                                    String userInput,
                                    ToolDecision decision,
                                    List<AgentToolsService.ToolCallRecord> toolCalls) {
        StringBuilder toolTrace = new StringBuilder();
        if (toolCalls.isEmpty()) {
            toolTrace.append("本轮未调用工具。\n");
        } else {
            for (AgentToolsService.ToolCallRecord call : toolCalls) {
                toolTrace.append("- toolName: ").append(call.toolName()).append("\n")
                        .append("  args: ").append(safeToJson(call.args())).append("\n")
                        .append("  status: ").append(call.status()).append("\n")
                        .append("  elapsedMs: ").append(call.elapsedMs()).append("\n")
                        .append("  result: ").append(call.result()).append("\n");
            }
        }

        String answerPrompt = "用户问题：" + userInput + "\n\n"
                + "模型工具决策：\n"
                + "- useTool: " + decision.useTool() + "\n"
                + "- toolName: " + decision.toolName() + "\n"
                + "- reason: " + decision.reason() + "\n\n"
                + "工具调用记录：\n" + toolTrace + "\n"
                + "请给出最终回答，要求：\n"
                + "1) 优先依据工具结果；\n"
                + "2) 若工具失败，明确说明失败原因并给出可执行的下一步建议；\n"
                + "3) 保持简洁且有结论。";

        return chatClient.prompt()
                .system("你是一个可靠的 AI Agent，总结时必须忠实于工具记录，禁止编造。")
                .user(answerPrompt)
                .call()
                .content();
    }

    private String buildToolSchemasPrompt(List<AgentToolsService.ToolSchema> schemas) {
        StringBuilder sb = new StringBuilder();
        for (AgentToolsService.ToolSchema schema : schemas) {
            sb.append("- name: ").append(schema.name()).append("\n")
                    .append("  description: ").append(schema.description()).append("\n")
                    .append("  args: ").append(safeToJson(schema.args())).append("\n");
        }
        return sb.toString();
    }

    private String safeToJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return String.valueOf(obj);
        }
    }

    private String extractJson(String raw) {
        if (!StringUtils.hasText(raw)) {
            return "{}";
        }
        String text = raw.trim();
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1);
        }
        return text;
    }

    private String toIntent(String toolName) {
        if ("queryWeather".equals(toolName)) return "WEATHER";
        if ("webSearch".equals(toolName)) return "WEB_SEARCH";
        return "GENERAL";
    }

    public record AgentReply(String intent,
                             String toolResult,
                             String answer,
                             List<AgentToolsService.ToolCallRecord> toolCalls) {
        public AgentReply(String intent, String toolResult, String answer) {
            this(intent, toolResult, answer, List.of());
        }
    }

    private record ToolDecision(boolean useTool, String toolName, Map<String, Object> args, String reason) {}
}

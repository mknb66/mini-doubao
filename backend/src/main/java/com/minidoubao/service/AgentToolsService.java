package com.minidoubao.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class AgentToolsService {

    private final ObjectMapper objectMapper;

    @Value("${weather.qweather.api-key:}")
    private String qweatherApiKey;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public List<ToolSchema> getToolSchemas() {
        Map<String, String> weatherArgs = new LinkedHashMap<>();
        weatherArgs.put("city", "城市名称，例如：北京、上海、深圳");

        Map<String, String> searchArgs = new LinkedHashMap<>();
        searchArgs.put("query", "要联网搜索的关键词，例如：Spring AI Function Calling");

        return List.of(
                new ToolSchema("queryWeather", "查询指定城市的实时天气，返回温度、湿度、风速等信息", weatherArgs),
                new ToolSchema("webSearch", "联网搜索指定主题，返回简要摘要与相关条目", searchArgs)
        );
    }

    public ToolCallRecord executeTool(String toolName, Map<String, Object> args) {
        long start = System.currentTimeMillis();
        Map<String, Object> safeArgs = args == null ? Map.of() : args;

        try {
            if (!StringUtils.hasText(toolName)) {
                long elapsed = System.currentTimeMillis() - start;
                return new ToolCallRecord("", safeArgs, "工具调用失败：toolName 为空", "FAILED", elapsed);
            }

            String result;
            switch (toolName) {
                case "queryWeather" -> {
                    String city = asTextArg(safeArgs, "city", "北京");
                    result = queryWeather(city);
                }
                case "webSearch" -> {
                    String query = asTextArg(safeArgs, "query", "");
                    result = webSearch(query);
                }
                default -> {
                    long elapsed = System.currentTimeMillis() - start;
                    return new ToolCallRecord(toolName, safeArgs, "工具调用失败：未知工具 " + toolName, "FAILED", elapsed);
                }
            }

            long elapsed = System.currentTimeMillis() - start;
            boolean failed = result != null && (result.startsWith("天气查询失败") || result.startsWith("联网搜索失败"));
            return new ToolCallRecord(toolName, safeArgs, result, failed ? "FAILED" : "SUCCESS", elapsed);
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - start;
            log.warn("[AgentTool] executeTool 失败, toolName={}, args={}", toolName, safeArgs, e);
            return new ToolCallRecord(toolName, safeArgs, "工具调用异常：" + e.getMessage(), "FAILED", elapsed);
        }
    }

    public Map<String, Object> parseArgsFromJsonNode(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return Map.of();
        }
        return objectMapper.convertValue(node, new TypeReference<>() {});
    }

    private String asTextArg(Map<String, Object> args, String key, String defaultValue) {
        Object raw = args.get(key);
        if (raw == null) {
            return defaultValue;
        }
        String text = String.valueOf(raw).trim();
        return text.isEmpty() ? defaultValue : text;
    }

    @Tool(description = "查询指定城市的实时天气，返回温度、湿度、风速等信息")
    public String queryWeather(@ToolParam(description = "城市名称，例如：北京、上海") String city) {
        try {
            if (!StringUtils.hasText(city)) {
                return "天气查询失败：城市不能为空";
            }
            String normalizedCity = city.trim();

            if (StringUtils.hasText(qweatherApiKey)) {
                try {
                    return queryByQWeather(normalizedCity);
                } catch (Exception e) {
                    log.warn("[AgentTool] 和风天气查询失败，降级到 Open-Meteo, city={}", normalizedCity, e);
                }
            } else {
                log.warn("[AgentTool] 未配置 QWEATHER_API_KEY，直接尝试 Open-Meteo, city={}", normalizedCity);
            }

            return queryByOpenMeteo(normalizedCity);
        } catch (Exception e) {
            log.warn("[AgentTool] queryWeather 失败, city={}，使用离线兜底", city, e);
            return offlineWeatherFallback(city);
        }
    }

    private String queryByQWeather(String city) throws Exception {
        String encodedCity = URLEncoder.encode(city, StandardCharsets.UTF_8);
        String cityLookupUrl = "https://geoapi.qweather.com/v2/city/lookup?location=" + encodedCity + "&key=" + qweatherApiKey;
        JsonNode cityJson = getJson(cityLookupUrl);

        if (!"200".equals(cityJson.path("code").asText())) {
            throw new RuntimeException("和风城市检索失败: code=" + cityJson.path("code").asText());
        }

        JsonNode location = cityJson.path("location");
        if (!location.isArray() || location.isEmpty()) {
            throw new RuntimeException("和风城市检索失败: 未找到城市");
        }

        JsonNode first = location.get(0);
        String locationId = first.path("id").asText();
        String name = first.path("name").asText(city);
        String adm2 = first.path("adm2").asText("");
        String adm1 = first.path("adm1").asText("");

        String weatherUrl = "https://devapi.qweather.com/v7/weather/now?location=" + locationId + "&key=" + qweatherApiKey;
        JsonNode weatherJson = getJson(weatherUrl);
        if (!"200".equals(weatherJson.path("code").asText())) {
            throw new RuntimeException("和风天气查询失败: code=" + weatherJson.path("code").asText());
        }

        JsonNode now = weatherJson.path("now");
        if (now.isMissingNode() || now.isNull()) {
            throw new RuntimeException("和风天气查询失败: now 为空");
        }

        String temp = now.path("temp").asText("-");
        String feelsLike = now.path("feelsLike").asText("-");
        String text = now.path("text").asText("未知");
        String humidity = now.path("humidity").asText("-");
        String windDir = now.path("windDir").asText("-");
        String windScale = now.path("windScale").asText("-");

        return String.format("天气查询结果：%s（%s%s），天气 %s，温度 %s°C，体感 %s°C，湿度 %s%%，风向 %s，风力 %s 级。",
                name, adm1, adm2, text, temp, feelsLike, humidity, windDir, windScale);
    }

    private String queryByOpenMeteo(String city) throws Exception {
        String encodedCity = URLEncoder.encode(city, StandardCharsets.UTF_8);
        String geoUrl = "https://geocoding-api.open-meteo.com/v1/search?name=" + encodedCity + "&count=1&language=zh&format=json";
        JsonNode geoJson = getJson(geoUrl);
        JsonNode results = geoJson.path("results");
        if (!results.isArray() || results.isEmpty()) {
            return "未找到城市：" + city;
        }

        JsonNode first = results.get(0);
        double lat = first.path("latitude").asDouble();
        double lng = first.path("longitude").asDouble();
        String resolvedName = first.path("name").asText(city);
        String country = first.path("country").asText("");

        String weatherUrl = "https://api.open-meteo.com/v1/forecast?latitude=" + lat +
                "&longitude=" + lng +
                "&current=temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m&timezone=Asia%2FShanghai";

        JsonNode weatherJson = getJson(weatherUrl);
        JsonNode current = weatherJson.path("current");
        if (current.isMissingNode() || current.isNull()) {
            return "天气查询失败：未获取到实时天气";
        }

        double temp = current.path("temperature_2m").asDouble();
        int humidity = current.path("relative_humidity_2m").asInt();
        double wind = current.path("wind_speed_10m").asDouble();
        int weatherCode = current.path("weather_code").asInt(-1);

        return String.format("天气查询结果：%s %s，温度 %.1f°C，湿度 %d%%，风速 %.1f km/h，天气码 %d。",
                resolvedName, country, temp, humidity, wind, weatherCode);
    }

    @Tool(description = "联网搜索指定主题，返回简要摘要与相关条目")
    public String webSearch(@ToolParam(description = "搜索关键词，例如：Spring AI Function Calling") String query) {
        try {
            if (query == null || query.isBlank()) {
                return "联网搜索失败：query 不能为空";
            }

            String encoded = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8);
            String url = "https://api.duckduckgo.com/?q=" + encoded + "&format=json&no_html=1&skip_disambig=1";
            JsonNode json = getJson(url);

            String heading = json.path("Heading").asText("");
            String abstractText = json.path("AbstractText").asText("");

            List<String> lines = new ArrayList<>();
            if (!heading.isBlank()) lines.add("标题：" + heading);
            if (!abstractText.isBlank()) lines.add("摘要：" + abstractText);

            JsonNode related = json.path("RelatedTopics");
            if (related.isArray()) {
                int count = 0;
                for (JsonNode node : related) {
                    if (count >= 3) break;
                    String text = node.path("Text").asText("");
                    if (!text.isBlank()) {
                        lines.add("相关：" + text);
                        count++;
                    }
                }
            }

            if (lines.isEmpty()) {
                return "联网搜索结果较少：未找到可用摘要，请尝试更具体关键词（" + query + "）";
            }
            return String.join("\n", lines);
        } catch (Exception e) {
            log.warn("[AgentTool] webSearch 失败, query={}", query, e);
            return "联网搜索失败：" + e.getMessage();
        }
    }

    private JsonNode getJson(String url) throws Exception {
        Exception last = null;
        int maxAttempts = 3;
        for (int i = 1; i <= maxAttempts; i++) {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(Duration.ofSeconds(10))
                        .header("User-Agent", "MiniDoubao-Agent/1.0")
                        .GET()
                        .build();
                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    throw new RuntimeException("HTTP " + resp.statusCode());
                }
                return objectMapper.readTree(resp.body());
            } catch (Exception e) {
                last = e;
                if (i < maxAttempts) {
                    try {
                        Thread.sleep(300L * i);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        throw new RuntimeException("调用外部接口失败: " + (last != null ? last.getMessage() : "unknown"), last);
    }

    private String offlineWeatherFallback(String city) {
        String c = StringUtils.hasText(city) ? city.trim() : "该城市";
        return "天气服务当前不可用（网络受限或第三方接口超时）。\n"
                + "已收到查询城市：" + c + "。\n"
                + "请稍后重试，或在服务器配置 QWEATHER_API_KEY 后使用国内天气源。";
    }

    public record ToolSchema(String name, String description, Map<String, String> args) {}

    public record ToolCallRecord(String toolName, Map<String, Object> args, String result, String status, long elapsedMs) {}
}

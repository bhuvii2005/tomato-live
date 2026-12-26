package com.tomato.live.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.*;

/**
 * Integrates with Gemini's Function/Tool Calling REST API using Spring RestClient.
 * Forces the model to call our read-only backend tools (never fabricating statuses)
 * and verifies that the generated text aligns with the verified database status.
 */
@Component
public class GeminiToolCallingClient {

    private static final Logger log = LoggerFactory.getLogger(GeminiToolCallingClient.class);

    private final AppProperties properties;
    private final SupportTools supportTools;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;

    public GeminiToolCallingClient(AppProperties properties,
                                   SupportTools supportTools,
                                   ObjectMapper objectMapper) {
        this.properties = properties;
        this.supportTools = supportTools;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(4));
        requestFactory.setReadTimeout(Duration.ofSeconds(8));
        this.restClient = RestClient.builder()
                .baseUrl("https://generativelanguage.googleapis.com")
                .requestFactory(requestFactory)
                .build();
    }

    public boolean isConfigured() {
        String key = properties.getAi().getGeminiApiKey();
        return key != null && !key.isBlank();
    }

    public record LlmResult(String answer, List<String> toolsCalled) {}

    public Optional<LlmResult> askWithTools(UUID orderId, String question, String verifiedStatus) {
        if (!isConfigured()) {
            return Optional.empty();
        }

        try {
            List<Map<String, Object>> contents = new ArrayList<>();
            contents.add(Map.of(
                    "role", "user",
                    "parts", List.of(Map.of("text",
                            "Customer question about order_id=" + orderId + ": \"" + question + "\". " +
                                    "Always call tools first to fetch real order details, timeline, live tracking, and dispatch diagnostics. " +
                                    "NEVER invent or guess a status, ETA, or location."))
            ));

            List<Map<String, Object>> toolDeclarations = List.of(Map.of(
                    "functionDeclarations", List.of(
                            toolSpec("get_order_details", "Fetch authoritative order status, payment status, timestamps, and rider assignment from PostgreSQL."),
                            toolSpec("get_order_timeline", "Fetch order state transition history and exact stage durations."),
                            toolSpec("get_live_tracking", "Fetch live rider GPS coordinates, online status, distance remaining, and current ETA from Redis."),
                            toolSpec("get_dispatch_diagnostics", "Fetch dispatch offers, timeouts, nearby online riders, and surge status.")
                    )
            ));

            Map<String, Object> systemInstruction = Map.of(
                    "parts", List.of(Map.of("text",
                            "You are Tomato Live AI Support. Answer concisely and accurately using ONLY data returned by tool calls. " +
                                    "Always explicitly include the exact current order status word (e.g. PLACED, ACCEPTED, READY, PICKED_UP, DELIVERED, CANCELLED). " +
                                    "Never fabricate or contradict tool outputs."))
            );

            List<String> toolsCalled = new ArrayList<>();
            String model = properties.getAi().getGeminiModel();
            String apiKey = properties.getAi().getGeminiApiKey();

            for (int turn = 0; turn < 4; turn++) {
                Map<String, Object> body = Map.of(
                        "systemInstruction", systemInstruction,
                        "contents", contents,
                        "tools", toolDeclarations,
                        "generationConfig", Map.of("temperature", 0.1)
                );

                String rawResp = restClient.post()
                        .uri("/v1beta/models/{model}:generateContent?key={key}", model, apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(body)
                        .retrieve()
                        .body(String.class);

                JsonNode root = objectMapper.readTree(rawResp);
                JsonNode candidate = root.path("candidates").path(0).path("content");
                JsonNode parts = candidate.path("parts");
                if (!parts.isArray() || parts.isEmpty()) break;

                List<Map<String, Object>> functionResponseParts = new ArrayList<>();
                StringBuilder textAnswer = new StringBuilder();

                for (JsonNode part : parts) {
                    if (part.has("functionCall")) {
                        String fnName = part.path("functionCall").path("name").asText();
                        toolsCalled.add(fnName);
                        Map<String, Object> toolOutput = supportTools.executeTool(fnName, orderId);
                        functionResponseParts.add(Map.of(
                                "functionResponse", Map.of(
                                        "name", fnName,
                                        "response", toolOutput
                                )
                        ));
                    } else if (part.has("text")) {
                        textAnswer.append(part.path("text").asText());
                    }
                }

                if (!functionResponseParts.isEmpty()) {
                    // Append model's functionCall turn + our tool results turn
                    contents.add(objectMapper.convertValue(candidate, Map.class));
                    contents.add(Map.of("role", "user", "parts", functionResponseParts));
                } else if (!textAnswer.isEmpty()) {
                    String answer = textAnswer.toString().trim();
                    // Grounding guardrail: ensure tools were called and answer never contradicts verifiedStatus
                    if (!toolsCalled.isEmpty() && passesGroundingCheck(answer, verifiedStatus)) {
                        return Optional.of(new LlmResult(answer, toolsCalled));
                    }
                    log.warn("Gemini response failed grounding guardrail (toolsCalled={}, verifiedStatus={}); falling back",
                            toolsCalled.size(), verifiedStatus);
                    return Optional.empty();
                }
            }
        } catch (Exception e) {
            log.warn("Gemini tool calling unavailable ({}); using grounded deterministic engine", e.getMessage());
        }
        return Optional.empty();
    }

    private boolean passesGroundingCheck(String answer, String verifiedStatus) {
        String upper = answer.toUpperCase();
        // Must explicitly reflect the verified DB status and never falsely claim a different terminal state
        if (!upper.contains(verifiedStatus.toUpperCase())) return false;
        if (!"DELIVERED".equals(verifiedStatus) && upper.contains("HAS BEEN DELIVERED")) return false;
        if (!"CANCELLED".equals(verifiedStatus) && upper.contains("HAS BEEN CANCELLED")) return false;
        return true;
    }

    private Map<String, Object> toolSpec(String name, String description) {
        return Map.of(
                "name", name,
                "description", description,
                "parameters", Map.of(
                        "type", "OBJECT",
                        "properties", Map.of(
                                "order_id", Map.of("type", "STRING", "description", "UUID of the order")
                        ),
                        "required", List.of("order_id")
                )
        );
    }
}

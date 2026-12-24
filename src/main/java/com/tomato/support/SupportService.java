package com.tomato.support;

import com.tomato.order.Order;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class SupportService {

    private static final Logger log = LoggerFactory.getLogger(SupportService.class);

    private final SupportTools tools;
    private final OrderRepository orderRepository;
    private final ObjectMapper objectMapper;
    private final String openAiApiKey;
    private final String openAiModel;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public SupportService(SupportTools tools,
                          OrderRepository orderRepository,
                          ObjectMapper objectMapper,
                          @Value("${app.ai.openai-api-key:}") String openAiApiKey,
                          @Value("${app.ai.openai-model:gpt-4o-mini}") String openAiModel) {
        this.tools = tools;
        this.orderRepository = orderRepository;
        this.objectMapper = objectMapper;
        this.openAiApiKey = openAiApiKey;
        this.openAiModel = openAiModel;
    }

    public Map<String, Object> ask(Order order, String question) {
        List<Map<String, Object>> toolCalls = new ArrayList<>();

        Map<String, Object> details = tools.getOrderDetails(order);
        toolCalls.add(toolTrace("getOrderDetails", Map.of("order_id", order.getId()), details));

        Map<String, Object> timeline = tools.getOrderTimeline(order.getId());
        toolCalls.add(toolTrace("getOrderTimeline", Map.of("order_id", order.getId()), timeline));

        Map<String, Object> riderEta = tools.getRiderLocationAndEta(order);
        toolCalls.add(toolTrace("getRiderLocationAndEta", Map.of("order_id", order.getId()), riderEta));

        Map<String, Object> dispatch = tools.getDispatchStatus(order.getId());
        toolCalls.add(toolTrace("getDispatchStatus", Map.of("order_id", order.getId()), dispatch));

        Map<String, Object> delay = tools.classifyDelayReason(order);
        toolCalls.add(toolTrace("classifyDelayReason", Map.of("order_id", order.getId()), delay));

        String answer = null;
        String engine = "grounded-tool-synthesizer";

        if (openAiApiKey != null && !openAiApiKey.isBlank()) {
            try {
                answer = synthesizeWithOpenAi(order, question, toolCalls);
                engine = "openai-" + openAiModel;
            } catch (Exception ex) {
                log.warn("OpenAI support synthesis failed, falling back to deterministic synthesizer: {}", ex.getMessage());
            }
        }

        if (answer == null || answer.isBlank()) {
            answer = synthesizeDeterministically(order, question, riderEta, dispatch, delay);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("order_id", order.getId());
        response.put("status", order.getStatus().name());
        response.put("payment_status", order.getPaymentStatus().name());
        response.put("answer", answer);
        response.put("delay_reason", delay.get("delay_reason"));
        response.put("delayed", delay.get("delayed"));
        response.put("delay_summary", delay.get("summary"));
        response.put("eta_minutes", riderEta.get("eta_minutes"));
        response.put("distance_km", riderEta.get("distance_km"));
        response.put("grounded", true);
        response.put("engine", engine);
        response.put("tool_calls", toolCalls);
        return response;
    }

    public Map<String, Object> getDelaySummaryForOps() {
        List<Order> activeOrders = orderRepository.findByStatusIn(
                List.of(OrderStatus.PLACED, OrderStatus.ACCEPTED, OrderStatus.READY, OrderStatus.PICKED_UP)
        );

        Map<String, Integer> counts = new LinkedHashMap<>();
        List<Map<String, Object>> delayedOrders = new ArrayList<>();

        for (Order order : activeOrders) {
            Map<String, Object> c = tools.classifyDelayReason(order);
            String reason = String.valueOf(c.get("delay_reason"));
            counts.merge(reason, 1, Integer::sum);
            if (Boolean.TRUE.equals(c.get("delayed"))) {
                delayedOrders.add(c);
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total_active_orders", activeOrders.size());
        result.put("delayed_order_count", delayedOrders.size());
        result.put("reason_breakdown", counts);
        result.put("delayed_orders", delayedOrders);
        return result;
    }

    private Map<String, Object> toolTrace(String name, Map<String, Object> args, Map<String, Object> result) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("tool", name);
        entry.put("arguments", args);
        entry.put("result", result);
        return entry;
    }

    private String synthesizeDeterministically(Order order,
                                               String question,
                                               Map<String, Object> riderEta,
                                               Map<String, Object> dispatch,
                                               Map<String, Object> delay) {
        String q = question != null ? question.toLowerCase() : "";
        String status = order.getStatus().name();
        Object etaMin = riderEta.get("eta_minutes");
        Object distKm = riderEta.get("distance_km");
        Object riderId = riderEta.get("rider_id");
        String delaySummary = String.valueOf(delay.get("summary"));
        String delayReason = String.valueOf(delay.get("delay_reason"));

        StringBuilder sb = new StringBuilder();
        sb.append("Order #").append(order.getId()).append(" is currently in status ").append(status);
        sb.append(" (payment: ").append(order.getPaymentStatus().name()).append("). ");

        if (order.getStatus() == OrderStatus.DELIVERED) {
            sb.append("It has already been delivered.");
            return sb.toString();
        }
        if (order.getStatus() == OrderStatus.CANCELLED) {
            sb.append(delaySummary);
            return sb.toString();
        }

        boolean askingLate = q.contains("late") || q.contains("delay") || q.contains("slow")
                || q.contains("why") || q.contains("taking so long");

        if (riderId != null) {
            sb.append("Rider #").append(riderId).append(" is assigned");
            if (riderEta.get("rider_lat") != null) {
                sb.append(" (last seen ").append(riderEta.get("last_ping_age_seconds")).append("s ago)");
            }
            sb.append(". ");
        } else if (order.getStatus() == OrderStatus.READY) {
            sb.append("No rider is assigned yet (")
                    .append(dispatch.get("pending_offers")).append(" pending offer(s), ")
                    .append(dispatch.get("expired_offers")).append(" expired, ")
                    .append(dispatch.get("rejected_offers")).append(" rejected, ")
                    .append(dispatch.get("available_riders_now")).append(" free rider(s) online). ");
        }

        if (etaMin != null && distKm != null) {
            sb.append("Estimated arrival is about ").append(etaMin)
                    .append(" minute(s) (").append(distKm).append(" km remaining). ");
        }

        if (askingLate || Boolean.TRUE.equals(delay.get("delayed"))) {
            sb.append("Delay classification: ").append(delayReason).append(" — ").append(delaySummary);
        } else {
            sb.append(delaySummary);
        }

        return sb.toString().trim();
    }

    private String synthesizeWithOpenAi(Order order, String question, List<Map<String, Object>> toolCalls)
            throws Exception {
        String toolContext = objectMapper.writeValueAsString(toolCalls);
        String systemPrompt = """
                You are Tomato's grounded customer support assistant.
                Answer ONLY using facts from the provided tool_calls JSON.
                NEVER invent an order status, rider ID, location, ETA, or delay reason.
                Always state the exact current order status and delay classification from the tool results.
                Keep your answer concise (2-4 sentences).
                """;

        Map<String, Object> body = Map.of(
                "model", openAiModel,
                "temperature", 0.0,
                "messages", List.of(
                        Map.of("role", "system", "content", systemPrompt),
                        Map.of("role", "user", "content",
                                "Question: " + question + "\n\nTool Results:\n" + toolContext)
                )
        );

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("https://api.openai.com/v1/chat/completions"))
                .header("Authorization", "Bearer " + openAiApiKey)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("OpenAI API returned HTTP " + response.statusCode());
        }
        JsonNode root = objectMapper.readTree(response.body());
        return root.path("choices").path(0).path("message").path("content").asText();
    }
}

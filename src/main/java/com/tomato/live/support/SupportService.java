package com.tomato.live.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.Role;
import com.tomato.live.common.ApiException;
import com.tomato.live.orders.OrderEntity;
import com.tomato.live.orders.OrderRepository;
import com.tomato.live.orders.OrderService;
import com.tomato.live.orders.OrderStatus;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class SupportService {

    private static final Pattern UUID_PATTERN = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
    );

    private final OrderRepository orderRepository;
    private final OrderService orderService;
    private final SupportTools supportTools;
    private final DelayClassifier delayClassifier;
    private final GeminiToolCallingClient geminiClient;
    private final SupportInteractionRepository interactionRepository;
    private final ObjectMapper objectMapper;

    public SupportService(OrderRepository orderRepository,
                          OrderService orderService,
                          SupportTools supportTools,
                          DelayClassifier delayClassifier,
                          GeminiToolCallingClient geminiClient,
                          SupportInteractionRepository interactionRepository,
                          ObjectMapper objectMapper) {
        this.orderRepository = orderRepository;
        this.orderService = orderService;
        this.supportTools = supportTools;
        this.delayClassifier = delayClassifier;
        this.geminiClient = geminiClient;
        this.interactionRepository = interactionRepository;
        this.objectMapper = objectMapper;
    }

    public Map<String, Object> ask(AuthenticatedUser actor, UUID requestedOrderId, String question) {
        OrderEntity order = resolveOrder(actor, requestedOrderId, question);
        orderService.enforceReadAccess(actor, order);

        // Execute authoritative read-only tools for grounded verification + ops classification
        Map<String, Object> details = supportTools.getOrderDetails(order.getId());
        Map<String, Object> timeline = supportTools.getOrderTimeline(order.getId());
        Map<String, Object> tracking = supportTools.getLiveTracking(order.getId());
        Map<String, Object> dispatch = supportTools.getDispatchDiagnostics(order.getId());

        DelayClassifier.DelayClassification classification =
                delayClassifier.classify(details, timeline, tracking, dispatch);

        String verifiedStatus = String.valueOf(details.get("status"));
        List<String> defaultTools = List.of(
                "get_order_details", "get_order_timeline", "get_live_tracking", "get_dispatch_diagnostics"
        );

        String answer;
        List<String> toolsCalled;
        String provider;

        Optional<GeminiToolCallingClient.LlmResult> llmResult =
                geminiClient.askWithTools(order.getId(), question, verifiedStatus);
        if (llmResult.isPresent()) {
            answer = llmResult.get().answer();
            toolsCalled = llmResult.get().toolsCalled();
            provider = "gemini";
        } else {
            answer = synthesizeGroundedAnswer(question, details, timeline, tracking, dispatch, classification);
            toolsCalled = defaultTools;
            provider = "grounded-tools-engine";
        }

        // Persist interaction + delay classification for Ops audit/dashboard
        SupportInteractionEntity entity = new SupportInteractionEntity();
        entity.setId(UUID.randomUUID());
        entity.setOrderId(order.getId());
        entity.setUserId(actor.id());
        entity.setQuestion(question);
        entity.setAnswer(answer);
        entity.setVerifiedStatus(verifiedStatus);
        entity.setDelayReasonCode(classification.reasonCode().name());
        entity.setDelayConfidence(classification.confidence());
        entity.setEvidenceJson(toJson(classification.evidence()));
        entity.setToolsCalledJson(toJson(toolsCalled));
        entity.setCreatedAt(Instant.now());
        interactionRepository.save(entity);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("answer", answer);
        resp.put("order_id", order.getId());
        resp.put("verified_status", verifiedStatus);
        resp.put("payment_status", details.get("payment_status"));
        resp.put("eta_seconds", tracking.get("eta_seconds"));
        resp.put("eta_at", tracking.get("eta_at"));
        resp.put("distance_remaining_km", tracking.get("distance_remaining_km"));
        resp.put("delay_classification", Map.of(
                "reason_code", classification.reasonCode().name(),
                "confidence", classification.confidence(),
                "evidence", classification.evidence(),
                "ops_action", classification.opsAction()
        ));
        resp.put("tools_called", toolsCalled);
        resp.put("llm_provider", provider);
        return resp;
    }

    public Map<String, Object> getOpsDelaySummary(AuthenticatedUser actor) {
        if (actor.role() != Role.ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only admins can view ops delay classifications");
        }
        List<SupportInteractionEntity> recent = interactionRepository.findTop50ByOrderByCreatedAtDesc();
        Map<String, Long> counts = new LinkedHashMap<>();
        List<Map<String, Object>> items = new ArrayList<>();
        for (SupportInteractionEntity s : recent) {
            counts.merge(s.getDelayReasonCode(), 1L, Long::sum);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", s.getId());
            row.put("order_id", s.getOrderId());
            row.put("verified_status", s.getVerifiedStatus());
            row.put("delay_reason_code", s.getDelayReasonCode());
            row.put("delay_confidence", s.getDelayConfidence());
            row.put("question", s.getQuestion());
            row.put("created_at", s.getCreatedAt());
            items.add(row);
        }
        return Map.of("counts_by_reason", counts, "recent_classifications", items);
    }

    private OrderEntity resolveOrder(AuthenticatedUser actor, UUID requestedOrderId, String question) {
        UUID orderId = requestedOrderId;
        if (orderId == null && question != null) {
            Matcher m = UUID_PATTERN.matcher(question);
            if (m.find()) {
                orderId = UUID.fromString(m.group());
            }
        }
        if (orderId != null) {
            UUID finalId = orderId;
            return orderRepository.findById(finalId)
                    .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND",
                            "Order not found: " + finalId));
        }
        // Fall back to authenticated customer's most recent order
        return orderRepository.findTopByCustomerIdOrderByPlacedAtDesc(actor.id())
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND",
                        "No orders found for your account; please specify order_id"));
    }

    private String synthesizeGroundedAnswer(String question,
                                            Map<String, Object> details,
                                            Map<String, Object> timeline,
                                            Map<String, Object> tracking,
                                            Map<String, Object> dispatch,
                                            DelayClassifier.DelayClassification classification) {
        OrderStatus status = OrderStatus.valueOf(String.valueOf(details.get("status")));
        String paymentStatus = String.valueOf(details.get("payment_status"));
        String restaurantName = String.valueOf(details.get("restaurant_name"));
        boolean riderAssigned = Boolean.TRUE.equals(details.get("rider_assigned"));
        Integer etaSec = tracking.get("eta_seconds") != null ? ((Number) tracking.get("eta_seconds")).intValue() : null;
        Double distKm = tracking.get("distance_remaining_km") != null ? ((Number) tracking.get("distance_remaining_km")).doubleValue() : null;

        StringBuilder sb = new StringBuilder();
        sb.append("Your order from ").append(restaurantName)
                .append(" is currently in status ").append(status.name());

        switch (status) {
            case PLACED -> sb.append(" (payment status: ").append(paymentStatus).append(").");
            case ACCEPTED -> sb.append(" and is being prepared by the restaurant.");
            case READY -> {
                if (riderAssigned) {
                    sb.append(" and a rider has been assigned and is heading to pick it up.");
                } else {
                    sb.append(" and we are matching it to the nearest available rider.");
                }
            }
            case PICKED_UP -> sb.append(" and your rider is on the way to your dropoff location.");
            case DELIVERED -> sb.append(" and has been delivered.");
            case CANCELLED -> sb.append(" and was cancelled.");
        }

        if (!status.isTerminal() && etaSec != null && etaSec > 0) {
            int mins = Math.max(1, (int) Math.round(etaSec / 60.0));
            sb.append(" Estimated arrival: ~").append(mins).append(" min (").append(etaSec).append("s)");
            if (distKm != null && distKm > 0) {
                sb.append(", ").append(distKm).append(" km remaining");
            }
            sb.append(".");
        }

        if (classification.reasonCode() != DelayReasonCode.ON_TIME
                && classification.reasonCode() != DelayReasonCode.ORDER_DELIVERED
                && classification.reasonCode() != DelayReasonCode.ORDER_CANCELLED) {
            sb.append(" Delay insight [").append(classification.reasonCode().name()).append("]: ")
                    .append(String.join(" ", classification.evidence()));
        } else if (question != null && question.toLowerCase().contains("late")) {
            sb.append(" No abnormal delay is currently detected (").append(classification.reasonCode().name()).append(").");
        }

        return sb.toString();
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return "[]";
        }
    }
}

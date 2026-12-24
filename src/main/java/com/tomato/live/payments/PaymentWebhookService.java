package com.tomato.live.payments;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.common.ApiException;
import com.tomato.live.orders.*;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@Service
public class PaymentWebhookService {

    private final WebhookSignatureVerifier signatureVerifier;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbcTemplate;
    private final OrderRepository orderRepository;
    private final OrderStatusHistoryRepository historyRepository;
    private final ApplicationEventPublisher eventPublisher;

    public PaymentWebhookService(WebhookSignatureVerifier signatureVerifier,
                                 ObjectMapper objectMapper,
                                 JdbcTemplate jdbcTemplate,
                                 OrderRepository orderRepository,
                                 OrderStatusHistoryRepository historyRepository,
                                 ApplicationEventPublisher eventPublisher) {
        this.signatureVerifier = signatureVerifier;
        this.objectMapper = objectMapper;
        this.jdbcTemplate = jdbcTemplate;
        this.orderRepository = orderRepository;
        this.historyRepository = historyRepository;
        this.eventPublisher = eventPublisher;
    }

    public record PaymentData(
            @JsonAlias({"orderId"}) UUID orderId,
            BigDecimal amount
    ) {}

    public record WebhookPayload(
            String id,
            String type,
            PaymentData data
    ) {}

    @Transactional
    public Map<String, Object> processWebhook(String signatureHeader, byte[] rawBody) {
        // 1. Verify signature and timestamp freshness on exact raw bytes BEFORE parsing JSON
        signatureVerifier.verify(signatureHeader, rawBody);

        WebhookPayload payload;
        try {
            payload = objectMapper.readValue(rawBody, WebhookPayload.class);
        } catch (Exception e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_PAYLOAD", "Malformed webhook JSON body");
        }

        if (payload.id() == null || payload.id().isBlank()
                || payload.type() == null || payload.type().isBlank()
                || payload.data() == null || payload.data().orderId() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_WEBHOOK_PAYLOAD",
                    "Webhook payload must include id, type, and data.order_id");
        }

        UUID orderId = payload.data().orderId();
        OrderEntity order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND",
                        "Order not found for payment webhook: " + orderId));

        // 2. Atomic idempotency gate via payment_events primary key (event_id)
        String rawText = new String(rawBody, StandardCharsets.UTF_8);
        int inserted = jdbcTemplate.update(
                "INSERT INTO payment_events (event_id, order_id, event_type, amount, raw_payload, processed_at) " +
                        "VALUES (?, ?, ?, ?, ?, NOW()) ON CONFLICT (event_id) DO NOTHING",
                payload.id(), orderId, payload.type(), payload.data().amount(), rawText
        );

        if (inserted == 0) {
            // Replayed duplicate event ID -> idempotent no-op, zero state mutation
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("received", true);
            resp.put("idempotent", true);
            resp.put("event_id", payload.id());
            resp.put("order_id", orderId);
            resp.put("order_status", order.getStatus().name());
            resp.put("payment_status", order.getPaymentStatus().name());
            return resp;
        }

        Instant now = Instant.now();
        if ("payment.succeeded".equalsIgnoreCase(payload.type())) {
            order.setPaymentStatus(PaymentStatus.PAID);
            order.setUpdatedAt(now);

            // Transition PLACED -> ACCEPTED atomically once payment succeeds (ADR-005)
            if (order.getStatus() == OrderStatus.PLACED) {
                order.setStatus(OrderStatus.ACCEPTED);
                order.setAcceptedAt(now);
                historyRepository.save(new OrderStatusHistoryEntity(
                        order.getId(), OrderStatus.PLACED, OrderStatus.ACCEPTED, null,
                        "Payment succeeded (event " + payload.id() + ")", now
                ));
                eventPublisher.publishEvent(new OrderDomainEvents.OrderStatusChangedEvent(
                        order.getId(), OrderStatus.ACCEPTED, order.getRiderId(), now
                ));
            }
            orderRepository.save(order);
        } else if ("payment.failed".equalsIgnoreCase(payload.type())) {
            if (order.getPaymentStatus() != PaymentStatus.PAID) {
                order.setPaymentStatus(PaymentStatus.FAILED);
                order.setUpdatedAt(now);
                orderRepository.save(order);
            }
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("received", true);
        resp.put("idempotent", false);
        resp.put("event_id", payload.id());
        resp.put("order_id", orderId);
        resp.put("order_status", order.getStatus().name());
        resp.put("payment_status", order.getPaymentStatus().name());
        return resp;
    }
}

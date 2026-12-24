package com.tomato.live.tracking;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.orders.OrderDomainEvents;
import com.tomato.live.orders.OrderEntity;
import com.tomato.live.orders.OrderEtaCalculator;
import com.tomato.live.orders.OrderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Publishes realtime order tracking events onto Redis Pub/Sub channel `order:track:<orderId>`.
 * All SSE gateways across replicas subscribe to this channel and stream to connected customers.
 */
@Service
public class TrackingEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(TrackingEventPublisher.class);

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final OrderRepository orderRepository;
    private final OrderEtaCalculator etaCalculator;

    public TrackingEventPublisher(StringRedisTemplate redisTemplate,
                                  ObjectMapper objectMapper,
                                  OrderRepository orderRepository,
                                  OrderEtaCalculator etaCalculator) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.orderRepository = orderRepository;
        this.etaCalculator = etaCalculator;
    }

    public static String channelForOrder(UUID orderId) {
        return "order:track:" + orderId;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderStatusChanged(OrderDomainEvents.OrderStatusChangedEvent event) {
        orderRepository.findById(event.orderId()).ifPresent(order -> {
            OrderEtaCalculator.EtaSnapshot eta = etaCalculator.compute(order);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("event", "status_update");
            payload.put("order_id", order.getId());
            payload.put("status", order.getStatus().name());
            payload.put("payment_status", order.getPaymentStatus().name());
            payload.put("rider_id", order.getRiderId());
            payload.put("rider_location", eta.riderLocation());
            payload.put("eta_seconds", eta.etaSeconds());
            payload.put("eta_at", eta.etaAt());
            payload.put("distance_remaining_km", eta.distanceRemainingKm());
            payload.put("timestamp", event.timestamp());
            publish(order.getId(), payload);
        });
    }

    public void publishRiderAssigned(OrderEntity order) {
        OrderEtaCalculator.EtaSnapshot eta = etaCalculator.compute(order);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event", "rider_assigned");
        payload.put("order_id", order.getId());
        payload.put("status", order.getStatus().name());
        payload.put("rider_id", order.getRiderId());
        payload.put("rider_location", eta.riderLocation());
        payload.put("eta_seconds", eta.etaSeconds());
        payload.put("eta_at", eta.etaAt());
        payload.put("distance_remaining_km", eta.distanceRemainingKm());
        payload.put("timestamp", Instant.now());
        publish(order.getId(), payload);
    }

    public void publishLocationUpdate(UUID orderId, UUID riderId, double lat, double lng,
                                      double speedKmh, Double heading, Instant updatedAt) {
        orderRepository.findById(orderId).ifPresent(order -> {
            if (order.getStatus().isTerminal()) return;
            OrderEtaCalculator.EtaSnapshot eta = etaCalculator.compute(order);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("event", "location_update");
            payload.put("order_id", orderId);
            payload.put("status", order.getStatus().name());
            payload.put("rider_id", riderId);
            payload.put("lat", lat);
            payload.put("lng", lng);
            payload.put("speed_kmh", speedKmh);
            payload.put("heading", heading);
            payload.put("eta_seconds", eta.etaSeconds());
            payload.put("eta_at", eta.etaAt());
            payload.put("distance_remaining_km", eta.distanceRemainingKm());
            payload.put("timestamp", updatedAt);
            publish(orderId, payload);
        });
    }

    public void publish(UUID orderId, Map<String, Object> payload) {
        try {
            String json = objectMapper.writeValueAsString(payload);
            redisTemplate.convertAndSend(channelForOrder(orderId), json);
        } catch (Exception e) {
            log.warn("Failed to publish tracking event for order {}: {}", orderId, e.getMessage());
        }
    }
}

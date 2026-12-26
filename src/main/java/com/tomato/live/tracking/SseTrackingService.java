package com.tomato.live.tracking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.common.ApiException;
import com.tomato.live.orders.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Realtime SSE gateway bridging Redis Pub/Sub (`order:track:<orderId>`) to connected
 * customer `SseEmitter` streams. Scales horizontally across stateless API instances.
 */
@Service
public class SseTrackingService {

    private static final Logger log = LoggerFactory.getLogger(SseTrackingService.class);

    private final OrderRepository orderRepository;
    private final OrderService orderService;
    private final OrderEtaCalculator etaCalculator;
    private final RedisMessageListenerContainer listenerContainer;
    private final ObjectMapper objectMapper;

    private final Map<UUID, CopyOnWriteArrayList<SseEmitter>> emittersByOrder = new ConcurrentHashMap<>();
    private final Map<UUID, MessageListener> listenersByOrder = new ConcurrentHashMap<>();
    private final Object subscriptionLock = new Object();

    public SseTrackingService(OrderRepository orderRepository,
                              OrderService orderService,
                              OrderEtaCalculator etaCalculator,
                              RedisMessageListenerContainer listenerContainer,
                              ObjectMapper objectMapper) {
        this.orderRepository = orderRepository;
        this.orderService = orderService;
        this.etaCalculator = etaCalculator;
        this.listenerContainer = listenerContainer;
        this.objectMapper = objectMapper;
    }

    public SseEmitter subscribe(AuthenticatedUser actor, UUID orderId) {
        OrderEntity order = orderRepository.findById(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found: " + orderId));
        orderService.enforceReadAccess(actor, order);

        SseEmitter emitter = new SseEmitter(0L);

        // Immediately push current state snapshot + live ETA so client has data on frame 0
        OrderEtaCalculator.EtaSnapshot eta = etaCalculator.compute(order);
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("event", "snapshot");
        snapshot.put("order_id", order.getId());
        snapshot.put("status", order.getStatus().name());
        snapshot.put("payment_status", order.getPaymentStatus().name());
        snapshot.put("rider_id", order.getRiderId());
        snapshot.put("rider_location", eta.riderLocation());
        snapshot.put("pickup_location", Map.of("lat", order.getPickupLat(), "lng", order.getPickupLng()));
        snapshot.put("dropoff_location", Map.of("lat", order.getDropoffLat(), "lng", order.getDropoffLng()));
        snapshot.put("eta_seconds", eta.etaSeconds());
        snapshot.put("eta_at", eta.etaAt());
        snapshot.put("distance_remaining_km", eta.distanceRemainingKm());
        snapshot.put("timestamp", Instant.now());

        try {
            emitter.send(SseEmitter.event()
                    .name("snapshot")
                    .data(objectMapper.writeValueAsString(snapshot), MediaType.APPLICATION_JSON));
        } catch (Exception e) {
            emitter.completeWithError(e);
            return emitter;
        }

        if (order.getStatus().isTerminal()) {
            emitter.complete();
            return emitter;
        }

        registerEmitter(orderId, emitter);

        // Re-check terminal state in case order completed in the narrow window before Pub/Sub registration
        orderRepository.findById(orderId).ifPresent(latest -> {
            if (latest.getStatus().isTerminal()) {
                emitter.complete();
                removeEmitter(orderId, emitter);
            }
        });
        return emitter;
    }

    private void registerEmitter(UUID orderId, SseEmitter emitter) {
        synchronized (subscriptionLock) {
            CopyOnWriteArrayList<SseEmitter> list = emittersByOrder.computeIfAbsent(orderId, k -> new CopyOnWriteArrayList<>());
            list.add(emitter);

            // Ref-counted Redis Pub/Sub subscription per order
            listenersByOrder.computeIfAbsent(orderId, id -> {
                MessageListener listener = (Message message, byte[] pattern) -> {
                    String json = new String(message.getBody(), StandardCharsets.UTF_8);
                    broadcast(id, json);
                };
                listenerContainer.addMessageListener(listener, new ChannelTopic(TrackingEventPublisher.channelForOrder(id)));
                return listener;
            });
        }

        Runnable cleanup = () -> removeEmitter(orderId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> {
            emitter.complete();
            cleanup.run();
        });
        emitter.onError(ex -> cleanup.run());
    }

    private void broadcast(UUID orderId, String json) {
        CopyOnWriteArrayList<SseEmitter> list = emittersByOrder.get(orderId);
        if (list == null || list.isEmpty()) return;

        String eventName = "update";
        boolean terminal = false;
        try {
            JsonNode node = objectMapper.readTree(json);
            if (node.has("event")) eventName = node.get("event").asText("update");
            if (node.has("status")) {
                String s = node.get("status").asText("");
                terminal = "DELIVERED".equalsIgnoreCase(s) || "CANCELLED".equalsIgnoreCase(s);
            }
        } catch (Exception ignored) {}

        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name(eventName).data(json, MediaType.APPLICATION_JSON));
                if (terminal) {
                    emitter.complete();
                    removeEmitter(orderId, emitter);
                }
            } catch (Exception e) {
                removeEmitter(orderId, emitter);
            }
        }
    }

    private void removeEmitter(UUID orderId, SseEmitter emitter) {
        synchronized (subscriptionLock) {
            CopyOnWriteArrayList<SseEmitter> list = emittersByOrder.get(orderId);
            if (list != null) {
                list.remove(emitter);
                if (list.isEmpty()) {
                    emittersByOrder.remove(orderId, list);
                    MessageListener listener = listenersByOrder.remove(orderId);
                    if (listener != null) {
                        listenerContainer.removeMessageListener(listener);
                    }
                }
            }
        }
    }

    /**
     * Periodic SSE heartbeat prevents proxies and load balancers from closing idle streams.
     */
    @Scheduled(fixedRate = 15000)
    public void sendHeartbeats() {
        for (Map.Entry<UUID, CopyOnWriteArrayList<SseEmitter>> entry : emittersByOrder.entrySet()) {
            UUID orderId = entry.getKey();
            for (SseEmitter emitter : entry.getValue()) {
                try {
                    emitter.send(SseEmitter.event().comment("heartbeat " + Instant.now().getEpochSecond()));
                } catch (Exception e) {
                    log.debug("Removing dead SSE emitter for order {}", orderId);
                    removeEmitter(orderId, emitter);
                }
            }
        }
    }
}

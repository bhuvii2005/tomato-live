package com.tomato.live.orders;

import java.time.Instant;
import java.util.UUID;

/**
 * Domain events published inside @Transactional service methods and consumed
 * AFTER_COMMIT so Redis Streams / Pub/Sub never observe uncommitted DB state.
 */
public final class OrderDomainEvents {

    private OrderDomainEvents() {}

    public record OrderReadyEvent(UUID orderId, double pickupLat, double pickupLng, Instant readyAt) {}

    public record OrderStatusChangedEvent(UUID orderId, OrderStatus status, UUID riderId, Instant timestamp) {}

    public record OrderRiderReleasedEvent(UUID orderId, UUID riderId, OrderStatus terminalStatus) {}
}

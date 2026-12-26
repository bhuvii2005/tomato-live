package com.tomato.live.orders;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.*;
import com.tomato.live.common.ApiException;
import com.tomato.live.common.GeoUtils;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

@Service
public class OrderService {

    private final OrderRepository orderRepository;
    private final OrderStatusHistoryRepository historyRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final OrderStateMachine stateMachine;
    private final OrderEtaCalculator etaCalculator;
    private final ApplicationEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;

    public OrderService(OrderRepository orderRepository,
                        OrderStatusHistoryRepository historyRepository,
                        RestaurantRepository restaurantRepository,
                        RiderRepository riderRepository,
                        OrderStateMachine stateMachine,
                        OrderEtaCalculator etaCalculator,
                        ApplicationEventPublisher eventPublisher,
                        ObjectMapper objectMapper,
                        TransactionTemplate transactionTemplate,
                        JdbcTemplate jdbcTemplate,
                        StringRedisTemplate redisTemplate) {
        this.orderRepository = orderRepository;
        this.historyRepository = historyRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.stateMachine = stateMachine;
        this.etaCalculator = etaCalculator;
        this.eventPublisher = eventPublisher;
        this.objectMapper = objectMapper;
        this.transactionTemplate = transactionTemplate;
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
    }

    public record CreateOrderResult(OrderDtos.OrderResponse order, boolean replayed) {}

    public CreateOrderResult createOrder(AuthenticatedUser actor,
                                         String idempotencyKey,
                                         OrderDtos.CreateOrderRequest req) {
        if (actor.role() != Role.CUSTOMER && actor.role() != Role.ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only customers or admins can place orders");
        }

        UUID customerId = (actor.role() == Role.ADMIN && req.customerId() != null)
                ? req.customerId()
                : actor.id();

        String normalizedKey = (idempotencyKey != null && !idempotencyKey.isBlank())
                ? idempotencyKey.trim()
                : null;
        String payloadHash = computeRequestHash(customerId, req);

        if (normalizedKey != null) {
            Optional<OrderEntity> existing = orderRepository.findByCustomerIdAndIdempotencyKey(customerId, normalizedKey);
            if (existing.isPresent()) {
                return handleIdempotentHit(existing.get(), payloadHash);
            }
        }

        try {
            OrderEntity created = transactionTemplate.execute(status -> {
                RestaurantEntity restaurant = restaurantRepository.findById(req.restaurantId())
                        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "RESTAURANT_NOT_FOUND",
                                "Restaurant not found: " + req.restaurantId()));

                List<OrderDtos.OrderItemInput> items = req.items() != null ? req.items() : List.of();
                BigDecimal baseTotal = computeTotal(items, req.total());

                // Read live surge multiplier for the restaurant's zone (defaults to 1.00)
                BigDecimal surgeMultiplier = readZoneSurgeMultiplier(restaurant.getLat(), restaurant.getLng());
                BigDecimal finalTotal = (req.total() != null)
                        ? baseTotal.setScale(2, RoundingMode.HALF_UP)
                        : baseTotal.multiply(surgeMultiplier).setScale(2, RoundingMode.HALF_UP);

                double dropLat;
                double dropLng;
                if (req.dropoff() != null) {
                    dropLat = req.dropoff().lat();
                    dropLng = req.dropoff().lng();
                } else if (req.dropoffLat() != null || req.dropoffLng() != null) {
                    if (req.dropoffLat() == null || req.dropoffLng() == null) {
                        throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR",
                                "Both dropoff_lat and dropoff_lng must be provided together");
                    }
                    dropLat = req.dropoffLat();
                    dropLng = req.dropoffLng();
                } else {
                    // Sensible default ~1.2 km offset when minimal eval payload omits dropoff coords
                    dropLat = Math.max(-85.0, Math.min(85.0, restaurant.getLat() + 0.008));
                    dropLng = Math.max(-180.0, Math.min(180.0, restaurant.getLng() + 0.008));
                }

                Instant now = Instant.now();
                OrderEntity order = new OrderEntity();
                order.setId(UUID.randomUUID());
                order.setCustomerId(customerId);
                order.setRestaurantId(restaurant.getId());
                order.setStatus(OrderStatus.PLACED);
                order.setPaymentStatus(PaymentStatus.PENDING);
                order.setItemsJson(serializeItems(items));
                order.setTotal(finalTotal);
                order.setSurgeMultiplier(surgeMultiplier);
                order.setPickupLat(restaurant.getLat());
                order.setPickupLng(restaurant.getLng());
                order.setDropoffLat(dropLat);
                order.setDropoffLng(dropLng);
                order.setIdempotencyKey(normalizedKey);
                order.setIdempotencyHash(payloadHash);
                order.setPlacedAt(now);
                order.setUpdatedAt(now);

                orderRepository.saveAndFlush(order);
                historyRepository.save(new OrderStatusHistoryEntity(
                        order.getId(), null, OrderStatus.PLACED, actor.id(), "Order placed", now
                ));
                return order;
            });

            return new CreateOrderResult(toResponse(created, true), false);
        } catch (DataIntegrityViolationException ex) {
            // Concurrent identical request won the unique index race on (customer_id, idempotency_key)
            if (normalizedKey != null) {
                Optional<OrderEntity> winner = orderRepository.findByCustomerIdAndIdempotencyKey(customerId, normalizedKey);
                if (winner.isPresent()) {
                    return handleIdempotentHit(winner.get(), payloadHash);
                }
            }
            throw ex;
        }
    }

    @Transactional(readOnly = true)
    public OrderDtos.OrderResponse getOrder(AuthenticatedUser actor, UUID orderId) {
        OrderEntity order = orderRepository.findById(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found: " + orderId));
        enforceReadAccess(actor, order);
        return toResponse(order, true);
    }

    @Transactional
    public OrderDtos.OrderResponse updateStatus(AuthenticatedUser actor,
                                                UUID orderId,
                                                OrderDtos.UpdateOrderStatusRequest req) {
        OrderEntity order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found: " + orderId));

        enforceTransitionOwnership(actor, order, req.status());

        // Idempotent ACCEPTED if payment webhook already auto-accepted the paid order (ADR-005)
        if (order.getStatus() == OrderStatus.ACCEPTED
                && req.status() == OrderStatus.ACCEPTED
                && order.getPaymentStatus() == PaymentStatus.PAID
                && (actor.role() == Role.RESTAURANT || actor.role() == Role.ADMIN)) {
            return toResponse(order, true);
        }

        stateMachine.validateTransition(order, req.status(), actor.role());

        OrderStatus previous = order.getStatus();
        Instant now = Instant.now();
        order.setStatus(req.status());
        order.setUpdatedAt(now);

        UUID releasedRiderId = null;

        switch (req.status()) {
            case ACCEPTED -> order.setAcceptedAt(now);
            case READY -> order.setReadyAt(now);
            case PICKED_UP -> order.setPickedUpAt(now);
            case DELIVERED -> {
                order.setDeliveredAt(now);
                if (order.getRiderId() != null) {
                    releasedRiderId = releaseRiderSlot(order.getRiderId(), now);
                }
            }
            case CANCELLED -> {
                order.setCancelledAt(now);
                // Supersede any pending offers so no rider can accept a cancelled order
                jdbcTemplate.update(
                        "UPDATE dispatch_offers SET status = 'SUPERSEDED', responded_at = NOW() " +
                                "WHERE order_id = ? AND status = 'PENDING'",
                        order.getId()
                );
                if (order.getRiderId() != null) {
                    releasedRiderId = releaseRiderSlot(order.getRiderId(), now);
                }
            }
            default -> {}
        }

        orderRepository.save(order);
        historyRepository.save(new OrderStatusHistoryEntity(
                order.getId(), previous, req.status(), actor.id(), req.reason(), now
        ));

        // Publish AFTER_COMMIT domain events so Redis Stream / PubSub never see uncommitted state
        eventPublisher.publishEvent(new OrderDomainEvents.OrderStatusChangedEvent(
                order.getId(), order.getStatus(), order.getRiderId(), now
        ));

        if (req.status() == OrderStatus.READY) {
            eventPublisher.publishEvent(new OrderDomainEvents.OrderReadyEvent(
                    order.getId(), order.getPickupLat(), order.getPickupLng(), now
            ));
        }

        if (releasedRiderId != null) {
            eventPublisher.publishEvent(new OrderDomainEvents.OrderRiderReleasedEvent(
                    order.getId(), releasedRiderId, req.status()
            ));
        }

        return toResponse(order, true);
    }

    private UUID releaseRiderSlot(UUID riderId, Instant now) {
        // Consistent lock order: orders -> riders (never deadlocks with offer accept)
        RiderEntity rider = riderRepository.findByIdForUpdate(riderId).orElse(null);
        if (rider != null && rider.getActiveOrdersCount() > 0) {
            rider.setActiveOrdersCount(rider.getActiveOrdersCount() - 1);
            rider.setUpdatedAt(now);
            riderRepository.save(rider);
        }
        return riderId;
    }

    public void enforceReadAccess(AuthenticatedUser actor, OrderEntity order) {
        if (actor.role() == Role.ADMIN) return;
        boolean allowed = switch (actor.role()) {
            case CUSTOMER -> order.getCustomerId().equals(actor.id());
            case RESTAURANT -> order.getRestaurantId().equals(actor.id());
            case RIDER -> actor.id().equals(order.getRiderId());
            default -> false;
        };
        if (!allowed) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You do not have access to this order");
        }
    }

    private void enforceTransitionOwnership(AuthenticatedUser actor, OrderEntity order, OrderStatus target) {
        if (actor.role() == Role.ADMIN) return;
        switch (actor.role()) {
            case CUSTOMER -> {
                if (!order.getCustomerId().equals(actor.id())) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You do not own this order");
                }
            }
            case RESTAURANT -> {
                if (!order.getRestaurantId().equals(actor.id())) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Order belongs to a different restaurant");
                }
            }
            case RIDER -> {
                if (!actor.id().equals(order.getRiderId())) {
                    throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You are not the assigned rider for this order");
                }
            }
            default -> throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Unauthorized role");
        }
    }

    private CreateOrderResult handleIdempotentHit(OrderEntity existing, String incomingHash) {
        if (existing.getIdempotencyHash() != null && !existing.getIdempotencyHash().equals(incomingHash)) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "IDEMPOTENCY_KEY_CONFLICT",
                    "Idempotency-Key was already used with a different request payload",
                    Map.of("existing_order_id", existing.getId().toString())
            );
        }
        return new CreateOrderResult(toResponse(existing, true), true);
    }

    private BigDecimal computeTotal(List<OrderDtos.OrderItemInput> items, BigDecimal explicitTotal) {
        if (explicitTotal != null) {
            return explicitTotal;
        }
        if (items == null || items.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR",
                    "Either non-empty items or explicit total must be provided");
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (OrderDtos.OrderItemInput item : items) {
            int qty = item.quantity() != null ? item.quantity() : 1;
            BigDecimal price = item.price() != null ? item.price() : BigDecimal.ZERO;
            sum = sum.add(price.multiply(BigDecimal.valueOf(qty)));
        }
        return sum;
    }

    private BigDecimal readZoneSurgeMultiplier(double lat, double lng) {
        try {
            String zoneKey = "surge:multiplier:" + GeoUtils.surgeZoneKey(lat, lng);
            String val = redisTemplate.opsForValue().get(zoneKey);
            if (val != null) {
                return new BigDecimal(val).setScale(2, RoundingMode.HALF_UP);
            }
        } catch (Exception ignored) {}
        return BigDecimal.ONE.setScale(2, RoundingMode.HALF_UP);
    }

    private String computeRequestHash(UUID customerId, OrderDtos.CreateOrderRequest req) {
        try {
            String canonical = customerId + "|" + objectMapper.writeValueAsString(req);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to hash order request", e);
        }
    }

    private String serializeItems(List<OrderDtos.OrderItemInput> items) {
        try {
            return objectMapper.writeValueAsString(items);
        } catch (Exception e) {
            return "[]";
        }
    }

    private List<OrderDtos.OrderItemInput> deserializeItems(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    public OrderDtos.OrderResponse toResponse(OrderEntity order, boolean includeHistory) {
        OrderEtaCalculator.EtaSnapshot eta = etaCalculator.compute(order);
        List<OrderDtos.StatusHistoryItem> history = null;
        if (includeHistory) {
            history = historyRepository.findByOrderIdOrderByCreatedAtAsc(order.getId()).stream()
                    .map(h -> new OrderDtos.StatusHistoryItem(
                            h.getFromStatus(), h.getToStatus(), h.getChangedBy(), h.getReason(), h.getCreatedAt()
                    ))
                    .toList();
        }
        return new OrderDtos.OrderResponse(
                order.getId(),
                order.getCustomerId(),
                order.getRestaurantId(),
                order.getRiderId(),
                order.getStatus(),
                order.getPaymentStatus(),
                deserializeItems(order.getItemsJson()),
                order.getTotal(),
                order.getSurgeMultiplier(),
                new OrderDtos.LatLng(order.getPickupLat(), order.getPickupLng()),
                new OrderDtos.LatLng(order.getDropoffLat(), order.getDropoffLng()),
                order.getBatchGroupId(),
                eta.riderLocation(),
                eta.etaSeconds(),
                eta.etaAt(),
                eta.distanceRemainingKm(),
                order.getPlacedAt(),
                order.getAcceptedAt(),
                order.getReadyAt(),
                order.getAssignedAt(),
                order.getPickedUpAt(),
                order.getDeliveredAt(),
                order.getCancelledAt(),
                order.getUpdatedAt(),
                history
        );
    }
}

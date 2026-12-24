package com.tomato.live.support;

import com.tomato.live.auth.RestaurantEntity;
import com.tomato.live.auth.RestaurantRepository;
import com.tomato.live.dispatch.DispatchOfferEntity;
import com.tomato.live.dispatch.DispatchOfferRepository;
import com.tomato.live.dispatch.OfferStatus;
import com.tomato.live.dispatch.SurgeService;
import com.tomato.live.locations.RiderLocationService;
import com.tomato.live.orders.*;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Grounded read-only tools invoked by the AI Support agent (and Gemini function calling).
 * Every piece of order status, timing, tracking, and dispatch data comes exclusively from
 * live PostgreSQL and Redis state — never invented.
 */
@Component
public class SupportTools {

    private final OrderRepository orderRepository;
    private final RestaurantRepository restaurantRepository;
    private final OrderStatusHistoryRepository historyRepository;
    private final OrderEtaCalculator etaCalculator;
    private final DispatchOfferRepository offerRepository;
    private final RiderLocationService locationService;
    private final SurgeService surgeService;

    public SupportTools(OrderRepository orderRepository,
                        RestaurantRepository restaurantRepository,
                        OrderStatusHistoryRepository historyRepository,
                        OrderEtaCalculator etaCalculator,
                        DispatchOfferRepository offerRepository,
                        RiderLocationService locationService,
                        SurgeService surgeService) {
        this.orderRepository = orderRepository;
        this.restaurantRepository = restaurantRepository;
        this.historyRepository = historyRepository;
        this.etaCalculator = etaCalculator;
        this.offerRepository = offerRepository;
        this.locationService = locationService;
        this.surgeService = surgeService;
    }

    public Map<String, Object> executeTool(String toolName, UUID orderId) {
        return switch (toolName) {
            case "get_order_details" -> getOrderDetails(orderId);
            case "get_order_timeline" -> getOrderTimeline(orderId);
            case "get_live_tracking" -> getLiveTracking(orderId);
            case "get_dispatch_diagnostics" -> getDispatchDiagnostics(orderId);
            default -> Map.of("error", "Unknown tool: " + toolName);
        };
    }

    public Map<String, Object> getOrderDetails(UUID orderId) {
        OrderEntity order = orderRepository.findById(orderId).orElse(null);
        if (order == null) return Map.of("found", false);

        RestaurantEntity restaurant = restaurantRepository.findById(order.getRestaurantId()).orElse(null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("found", true);
        out.put("order_id", order.getId().toString());
        out.put("status", order.getStatus().name());
        out.put("payment_status", order.getPaymentStatus().name());
        out.put("total", order.getTotal());
        out.put("surge_multiplier", order.getSurgeMultiplier());
        out.put("restaurant_name", restaurant != null ? restaurant.getName() : "Restaurant");
        out.put("avg_prep_minutes", restaurant != null ? restaurant.getAvgPrepMinutes() : 15);
        out.put("rider_assigned", order.getRiderId() != null);
        out.put("rider_id", order.getRiderId() != null ? order.getRiderId().toString() : null);
        out.put("is_batched", order.getBatchGroupId() != null);
        out.put("placed_at", order.getPlacedAt());
        out.put("accepted_at", order.getAcceptedAt());
        out.put("ready_at", order.getReadyAt());
        out.put("assigned_at", order.getAssignedAt());
        out.put("picked_up_at", order.getPickedUpAt());
        out.put("delivered_at", order.getDeliveredAt());
        out.put("cancelled_at", order.getCancelledAt());
        return out;
    }

    public Map<String, Object> getOrderTimeline(UUID orderId) {
        OrderEntity order = orderRepository.findById(orderId).orElse(null);
        if (order == null) return Map.of("found", false);

        Instant now = Instant.now();
        List<OrderStatusHistoryEntity> history = historyRepository.findByOrderIdOrderByCreatedAtAsc(orderId);
        List<Map<String, Object>> events = new ArrayList<>();
        for (OrderStatusHistoryEntity h : history) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("from", h.getFromStatus() != null ? h.getFromStatus().name() : null);
            row.put("to", h.getToStatus().name());
            row.put("reason", h.getReason());
            row.put("at", h.getCreatedAt().toString());
            events.add(row);
        }

        long placedToAcceptedSec = secondsBetween(order.getPlacedAt(),
                order.getAcceptedAt() != null ? order.getAcceptedAt() : (order.getStatus() == OrderStatus.PLACED ? now : null));
        long prepSec = secondsBetween(order.getAcceptedAt(),
                order.getReadyAt() != null ? order.getReadyAt() : (order.getStatus() == OrderStatus.ACCEPTED ? now : null));
        long dispatchWaitSec = secondsBetween(order.getReadyAt(),
                order.getAssignedAt() != null ? order.getAssignedAt() : (order.getStatus() == OrderStatus.READY && order.getRiderId() == null ? now : null));
        long pickupWaitSec = secondsBetween(order.getAssignedAt(),
                order.getPickedUpAt() != null ? order.getPickedUpAt() : (order.getStatus() == OrderStatus.READY && order.getRiderId() != null ? now : null));
        long transitSec = secondsBetween(order.getPickedUpAt(),
                order.getDeliveredAt() != null ? order.getDeliveredAt() : (order.getStatus() == OrderStatus.PICKED_UP ? now : null));
        long totalElapsedSec = secondsBetween(order.getPlacedAt(),
                order.getDeliveredAt() != null ? order.getDeliveredAt()
                        : (order.getCancelledAt() != null ? order.getCancelledAt() : now));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("found", true);
        out.put("placed_to_accepted_seconds", placedToAcceptedSec);
        out.put("prep_seconds", prepSec);
        out.put("dispatch_wait_seconds", dispatchWaitSec);
        out.put("pickup_wait_seconds", pickupWaitSec);
        out.put("transit_seconds", transitSec);
        out.put("total_elapsed_seconds", totalElapsedSec);
        out.put("events", events);
        return out;
    }

    public Map<String, Object> getLiveTracking(UUID orderId) {
        OrderEntity order = orderRepository.findById(orderId).orElse(null);
        if (order == null) return Map.of("found", false);

        OrderEtaCalculator.EtaSnapshot eta = etaCalculator.compute(order);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("found", true);
        out.put("status", order.getStatus().name());
        out.put("eta_seconds", eta.etaSeconds());
        out.put("eta_at", eta.etaAt() != null ? eta.etaAt().toString() : null);
        out.put("distance_remaining_km", eta.distanceRemainingKm());
        if (eta.riderLocation() != null) {
            out.put("rider_online", eta.riderLocation().online());
            out.put("rider_lat", eta.riderLocation().lat());
            out.put("rider_lng", eta.riderLocation().lng());
            out.put("rider_speed_kmh", eta.riderLocation().speedKmh());
            out.put("rider_last_ping_at", eta.riderLocation().updatedAt().toString());
        } else {
            out.put("rider_online", order.getRiderId() != null && locationService.isRiderOnline(order.getRiderId()));
        }
        return out;
    }

    public Map<String, Object> getDispatchDiagnostics(UUID orderId) {
        OrderEntity order = orderRepository.findById(orderId).orElse(null);
        if (order == null) return Map.of("found", false);

        List<DispatchOfferEntity> offers = offerRepository.findByOrderIdOrderByCreatedAtAsc(orderId);
        long expired = offers.stream().filter(o -> o.getStatus() == OfferStatus.EXPIRED).count();
        long declined = offers.stream().filter(o -> o.getStatus() == OfferStatus.DECLINED).count();
        long pending = offers.stream().filter(o -> o.getStatus() == OfferStatus.PENDING).count();
        long accepted = offers.stream().filter(o -> o.getStatus() == OfferStatus.ACCEPTED).count();

        SurgeService.ZoneSurgeInfo surge = surgeService.evaluateZone(order.getPickupLat(), order.getPickupLng());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("found", true);
        out.put("total_offers_sent", offers.size());
        out.put("expired_offers", expired);
        out.put("declined_offers", declined);
        out.put("pending_offers", pending);
        out.put("accepted_offers", accepted);
        out.put("nearby_online_riders", surge.nearbyOnlineSupply());
        out.put("zone_ready_demand", surge.readyDemand());
        out.put("zone_surge_multiplier", surge.surgeMultiplier());
        out.put("zone_surging", surge.surging());
        return out;
    }

    private long secondsBetween(Instant start, Instant end) {
        if (start == null || end == null) return 0L;
        return Math.max(0L, Duration.between(start, end).getSeconds());
    }
}

package com.tomato.live.dispatch;

import com.tomato.live.common.GeoUtils;
import com.tomato.live.config.AppProperties;
import com.tomato.live.orders.OrderEntity;
import com.tomato.live.orders.OrderRepository;
import com.tomato.live.orders.OrderStatus;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * Bonus Feature: Route Batching (2 orders on one route to one rider).
 * Checks whether a rider who already has an active READY order at a nearby restaurant
 * can efficiently carry a second order heading along a compatible route vector.
 */
@Component
public class BatchingScorer {

    private final OrderRepository orderRepository;
    private final AppProperties properties;

    public BatchingScorer(OrderRepository orderRepository, AppProperties properties) {
        this.orderRepository = orderRepository;
        this.properties = properties;
    }

    public record BatchEvaluation(boolean batchable, UUID partnerOrderId, double scoreAdjustmentKm) {}

    public BatchEvaluation evaluate(UUID riderId, OrderEntity candidateOrder) {
        List<OrderEntity> activeOrders = orderRepository.findByRiderIdAndStatusIn(
                riderId, List.of(OrderStatus.READY)
        );
        if (activeOrders.isEmpty()) {
            return new BatchEvaluation(false, null, 0.0);
        }

        double maxPickupKm = properties.getDispatch().getBatchMaxPickupKm();
        double maxDetourKm = properties.getDispatch().getBatchMaxDetourKm();
        double minCosine = properties.getDispatch().getBatchMinCosineSimilarity();

        for (OrderEntity existing : activeOrders) {
            double pickupGapKm = GeoUtils.haversineKm(
                    existing.getPickupLat(), existing.getPickupLng(),
                    candidateOrder.getPickupLat(), candidateOrder.getPickupLng()
            );
            if (pickupGapKm > maxPickupKm) continue;

            double cosine = GeoUtils.directionCosineSimilarity(
                    existing.getPickupLat(), existing.getPickupLng(),
                    existing.getDropoffLat(), existing.getDropoffLng(),
                    candidateOrder.getPickupLat(), candidateOrder.getPickupLng(),
                    candidateOrder.getDropoffLat(), candidateOrder.getDropoffLng()
            );

            // Compute added detour if delivering existing -> candidate dropoff vs separate trips
            double directA = GeoUtils.haversineKm(
                    existing.getPickupLat(), existing.getPickupLng(),
                    existing.getDropoffLat(), existing.getDropoffLng());
            double dropoffGap = GeoUtils.haversineKm(
                    existing.getDropoffLat(), existing.getDropoffLng(),
                    candidateOrder.getDropoffLat(), candidateOrder.getDropoffLng());
            double directB = GeoUtils.haversineKm(
                    candidateOrder.getPickupLat(), candidateOrder.getPickupLng(),
                    candidateOrder.getDropoffLat(), candidateOrder.getDropoffLng());
            double detourKm = Math.max(0.0, (pickupGapKm + directA + dropoffGap) - Math.max(directA, directB));

            if (cosine >= minCosine || detourKm <= maxDetourKm) {
                // Strong preference to batch collinear orders on one route
                return new BatchEvaluation(true, existing.getId(), -0.8);
            }
        }

        // Rider has an incompatible active order -> mildly prefer idle riders
        return new BatchEvaluation(false, null, 0.5);
    }
}

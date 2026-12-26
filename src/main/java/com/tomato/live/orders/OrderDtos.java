package com.tomato.live.orders;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class OrderDtos {

    private OrderDtos() {}

    public record LatLng(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") @JsonAlias({"latitude"}) Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") @JsonAlias({"lon", "longitude"}) Double lng
    ) {}

    public record OrderItemInput(
            @JsonAlias({"id", "item_id", "menu_item_id", "itemName"}) String name,
            @JsonAlias({"qty"}) @Min(1) Integer quantity,
            @JsonAlias({"unit_price", "unitPrice"}) @DecimalMin("0.0") BigDecimal price
    ) {}

    public record CreateOrderRequest(
            @NotNull @JsonAlias({"restaurantId"}) UUID restaurantId,
            @JsonAlias({"customerId"}) UUID customerId,
            @Valid List<OrderItemInput> items,
            @DecimalMin("0.0") @JsonAlias({"amount", "total_amount", "totalAmount"}) BigDecimal total,
            @Valid @JsonAlias({"delivery_location", "destination", "dropoff_location"}) LatLng dropoff,
            @DecimalMin("-90.0") @DecimalMax("90.0") @JsonAlias({"delivery_lat", "dropoffLat"}) Double dropoffLat,
            @DecimalMin("-180.0") @DecimalMax("180.0") @JsonAlias({"delivery_lng", "dropoffLng"}) Double dropoffLng
    ) {}

    public record UpdateOrderStatusRequest(
            @NotNull OrderStatus status,
            String reason
    ) {}

    public record RiderLiveLocation(
            double lat,
            double lng,
            Double speedKmh,
            Double heading,
            Instant updatedAt,
            boolean online
    ) {}

    public record StatusHistoryItem(
            OrderStatus fromStatus,
            OrderStatus toStatus,
            UUID changedBy,
            String reason,
            Instant createdAt
    ) {}

    public record OrderResponse(
            UUID id,
            UUID customerId,
            UUID restaurantId,
            UUID riderId,
            OrderStatus status,
            PaymentStatus paymentStatus,
            List<OrderItemInput> items,
            BigDecimal total,
            BigDecimal surgeMultiplier,
            LatLng pickupLocation,
            LatLng dropoffLocation,
            UUID batchGroupId,
            RiderLiveLocation riderLocation,
            Integer etaSeconds,
            Instant etaAt,
            Double distanceRemainingKm,
            Instant placedAt,
            Instant acceptedAt,
            Instant readyAt,
            Instant assignedAt,
            Instant pickedUpAt,
            Instant deliveredAt,
            Instant cancelledAt,
            Instant updatedAt,
            List<StatusHistoryItem> statusHistory
    ) {}
}

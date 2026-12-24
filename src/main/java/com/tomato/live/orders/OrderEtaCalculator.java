package com.tomato.live.orders;

import com.tomato.live.common.GeoUtils;
import com.tomato.live.locations.LocationRedisKeys;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Service
public class OrderEtaCalculator {

    private final StringRedisTemplate redisTemplate;

    public OrderEtaCalculator(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public record EtaSnapshot(
            OrderDtos.RiderLiveLocation riderLocation,
            Integer etaSeconds,
            Instant etaAt,
            Double distanceRemainingKm
    ) {}

    public OrderDtos.RiderLiveLocation getRiderLiveLocation(UUID riderId) {
        if (riderId == null) return null;
        String idStr = riderId.toString();
        Map<Object, Object> entries = redisTemplate.opsForHash().entries(LocationRedisKeys.riderMeta(idStr));
        if (entries == null || entries.isEmpty()) {
            return null;
        }
        try {
            double lat = Double.parseDouble(String.valueOf(entries.get("lat")));
            double lng = Double.parseDouble(String.valueOf(entries.get("lng")));
            Double speed = entries.containsKey("speed_kmh") ? Double.parseDouble(String.valueOf(entries.get("speed_kmh"))) : GeoUtils.DEFAULT_SPEED_KMH;
            Double heading = entries.containsKey("heading") ? Double.parseDouble(String.valueOf(entries.get("heading"))) : null;
            Instant updatedAt = entries.containsKey("updated_at")
                    ? Instant.ofEpochMilli(Long.parseLong(String.valueOf(entries.get("updated_at"))))
                    : Instant.now();
            boolean online = Boolean.TRUE.equals(redisTemplate.hasKey(LocationRedisKeys.riderOnline(idStr)));
            return new OrderDtos.RiderLiveLocation(lat, lng, speed, heading, updatedAt, online);
        } catch (Exception e) {
            return null;
        }
    }

    public EtaSnapshot compute(OrderEntity order) {
        if (order.getStatus() == OrderStatus.DELIVERED || order.getStatus() == OrderStatus.CANCELLED) {
            return new EtaSnapshot(null, 0, Instant.now(), 0.0);
        }

        OrderDtos.RiderLiveLocation riderLoc = getRiderLiveLocation(order.getRiderId());
        double deliveryRoadKm = GeoUtils.roadDistanceKm(
                order.getPickupLat(), order.getPickupLng(),
                order.getDropoffLat(), order.getDropoffLng()
        );

        double remainingKm;
        int etaSec;

        if (order.getStatus() == OrderStatus.PICKED_UP && riderLoc != null) {
            remainingKm = GeoUtils.roadDistanceKm(
                    riderLoc.lat(), riderLoc.lng(),
                    order.getDropoffLat(), order.getDropoffLng()
            );
            etaSec = GeoUtils.travelTimeSeconds(remainingKm, riderLoc.speedKmh());
        } else if (order.getStatus() == OrderStatus.READY && riderLoc != null) {
            double toPickupKm = GeoUtils.roadDistanceKm(
                    riderLoc.lat(), riderLoc.lng(),
                    order.getPickupLat(), order.getPickupLng()
            );
            remainingKm = toPickupKm + deliveryRoadKm;
            etaSec = GeoUtils.travelTimeSeconds(toPickupKm, riderLoc.speedKmh())
                    + GeoUtils.PICKUP_BUFFER_SECONDS
                    + GeoUtils.travelTimeSeconds(deliveryRoadKm, riderLoc.speedKmh());
        } else {
            // Order not yet assigned or no live rider ping yet
            int prepBufferSec = switch (order.getStatus()) {
                case PLACED -> 900;     // ~15m prep + payment
                case ACCEPTED -> 600;   // ~10m remaining prep
                case READY -> 240;      // ~4m awaiting rider assignment + pickup
                default -> 180;
            };
            remainingKm = deliveryRoadKm;
            etaSec = prepBufferSec + GeoUtils.travelTimeSeconds(deliveryRoadKm, GeoUtils.DEFAULT_SPEED_KMH);
        }

        double roundedKm = Math.round(remainingKm * 100.0) / 100.0;
        return new EtaSnapshot(riderLoc, etaSec, Instant.now().plusSeconds(etaSec), roundedKm);
    }
}

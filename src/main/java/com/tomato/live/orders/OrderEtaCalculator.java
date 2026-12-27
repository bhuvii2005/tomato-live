package com.tomato.live.orders;

import com.tomato.live.common.GeoUtils;
import com.tomato.live.locations.LocationRedisKeys;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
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
        byte[] metaKey = LocationRedisKeys.riderMeta(idStr).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] onlineKey = LocationRedisKeys.riderOnline(idStr).getBytes(java.nio.charset.StandardCharsets.UTF_8);

        // Single pipelined Redis RTT for both metadata hash and 60s online TTL check
        List<Object> pipe = redisTemplate.executePipelined((org.springframework.data.redis.core.RedisCallback<Object>) conn -> {
            conn.hashCommands().hGetAll(metaKey);
            conn.keyCommands().exists(onlineKey);
            return null;
        });
        if (pipe == null || pipe.isEmpty() || !(pipe.get(0) instanceof Map<?, ?> rawMap) || rawMap.isEmpty()) {
            return null;
        }
        Map<String, String> entries = new java.util.HashMap<>();
        rawMap.forEach((k, v) -> entries.put(decodeRedis(k), decodeRedis(v)));
        try {
            double lat = Double.parseDouble(entries.get("lat"));
            double lng = Double.parseDouble(entries.get("lng"));
            Double speed = entries.containsKey("speed_kmh") ? Double.parseDouble(entries.get("speed_kmh")) : GeoUtils.DEFAULT_SPEED_KMH;
            Double heading = entries.containsKey("heading") ? Double.parseDouble(entries.get("heading")) : null;
            Instant updatedAt = entries.containsKey("updated_at")
                    ? Instant.ofEpochMilli(Long.parseLong(entries.get("updated_at")))
                    : Instant.now();
            Object onlineFlag = pipe.size() > 1 ? pipe.get(1) : null;
            boolean online = Boolean.TRUE.equals(onlineFlag) || (onlineFlag instanceof Number n && n.longValue() > 0);
            return new OrderDtos.RiderLiveLocation(lat, lng, speed, heading, updatedAt, online);
        } catch (Exception e) {
            return null;
        }
    }

    private String decodeRedis(Object obj) {
        if (obj instanceof byte[] b) return new String(b, java.nio.charset.StandardCharsets.UTF_8);
        return String.valueOf(obj);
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

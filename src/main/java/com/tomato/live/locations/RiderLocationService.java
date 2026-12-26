package com.tomato.live.locations;

import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.Role;
import com.tomato.live.common.ApiException;
import com.tomato.live.common.GeoUtils;
import com.tomato.live.config.AppProperties;
import com.tomato.live.tracking.TrackingEventPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.geo.*;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

@Service
public class RiderLocationService {

    private static final Logger log = LoggerFactory.getLogger(RiderLocationService.class);

    private final StringRedisTemplate redisTemplate;
    private final AppProperties properties;
    private final JdbcTemplate jdbcTemplate;
    private final TrackingEventPublisher trackingPublisher;

    public RiderLocationService(StringRedisTemplate redisTemplate,
                                AppProperties properties,
                                JdbcTemplate jdbcTemplate,
                                TrackingEventPublisher trackingPublisher) {
        this.redisTemplate = redisTemplate;
        this.properties = properties;
        this.jdbcTemplate = jdbcTemplate;
        this.trackingPublisher = trackingPublisher;
    }

    /**
     * Hot-path 5-second GPS ingestion.
     * Performs ZERO PostgreSQL writes; executes a single Redis pipeline for GEO, heartbeat,
     * 60s online TTL, metadata hash, and active order lookup.
     */
    public LocationDtos.LocationPingResponse ingestLocation(AuthenticatedUser actor,
                                                            UUID riderId,
                                                            LocationDtos.LocationPingRequest req) {
        if (actor.role() != Role.ADMIN && !(actor.role() == Role.RIDER && actor.id().equals(riderId))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Riders may only update their own location");
        }

        double lat = req.lat();
        double lng = req.lng();
        Instant now = Instant.now();
        long nowMs = now.toEpochMilli();
        String riderIdStr = riderId.toString();
        long ttlSec = properties.getLocation().getOfflineTimeoutSeconds();

        // Derive or blend speed via exponential moving average (EMA) from previous ping
        double speedKmh = computeSmoothedSpeed(riderIdStr, lat, lng, nowMs, req.speedKmh());

        byte[] geoKey = LocationRedisKeys.RIDERS_GEO.getBytes(StandardCharsets.UTF_8);
        byte[] hbKey = LocationRedisKeys.RIDERS_HEARTBEAT.getBytes(StandardCharsets.UTF_8);
        byte[] onlineKey = LocationRedisKeys.riderOnline(riderIdStr).getBytes(StandardCharsets.UTF_8);
        byte[] metaKey = LocationRedisKeys.riderMeta(riderIdStr).getBytes(StandardCharsets.UTF_8);
        byte[] activeOrdersKey = LocationRedisKeys.riderActiveOrders(riderIdStr).getBytes(StandardCharsets.UTF_8);
        byte[] member = riderIdStr.getBytes(StandardCharsets.UTF_8);

        Map<byte[], byte[]> meta = new HashMap<>();
        meta.put("lat".getBytes(StandardCharsets.UTF_8), String.valueOf(lat).getBytes(StandardCharsets.UTF_8));
        meta.put("lng".getBytes(StandardCharsets.UTF_8), String.valueOf(lng).getBytes(StandardCharsets.UTF_8));
        meta.put("speed_kmh".getBytes(StandardCharsets.UTF_8), String.valueOf(speedKmh).getBytes(StandardCharsets.UTF_8));
        meta.put("updated_at".getBytes(StandardCharsets.UTF_8), String.valueOf(nowMs).getBytes(StandardCharsets.UTF_8));
        if (req.heading() != null) {
            meta.put("heading".getBytes(StandardCharsets.UTF_8), String.valueOf(req.heading()).getBytes(StandardCharsets.UTF_8));
        }

        // Single round-trip Redis pipeline
        List<Object> results = redisTemplate.executePipelined((RedisCallback<Object>) conn -> {
            conn.geoCommands().geoAdd(geoKey, new Point(lng, lat), member);
            conn.zSetCommands().zAdd(hbKey, nowMs, member);
            conn.stringCommands().setEx(onlineKey, ttlSec, "1".getBytes(StandardCharsets.UTF_8));
            conn.hashCommands().hMSet(metaKey, meta);
            conn.setCommands().sMembers(activeOrdersKey);
            return null;
        });

        int notified = 0;
        Object lastResult = results.isEmpty() ? null : results.get(results.size() - 1);
        if (lastResult instanceof Collection<?> activeOrderIds) {
            for (Object rawOrderId : activeOrderIds) {
                try {
                    String orderIdStr = (rawOrderId instanceof byte[] bytes)
                            ? new String(bytes, StandardCharsets.UTF_8)
                            : String.valueOf(rawOrderId);
                    UUID orderId = UUID.fromString(orderIdStr);
                    trackingPublisher.publishLocationUpdate(orderId, riderId, lat, lng, speedKmh, req.heading(), now);
                    notified++;
                } catch (Exception e) {
                    log.debug("Skipping invalid active order id {} for rider {}", rawOrderId, riderId);
                }
            }
        }

        return new LocationDtos.LocationPingResponse(
                riderId, lat, lng, speedKmh, req.heading(), true, notified, now
        );
    }

    public Map<String, Object> getRiderLocationState(UUID riderId) {
        String idStr = riderId.toString();
        boolean online = isRiderOnline(riderId);
        Map<Object, Object> meta = redisTemplate.opsForHash().entries(LocationRedisKeys.riderMeta(idStr));
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("rider_id", riderId);
        resp.put("online", online);
        if (meta != null && !meta.isEmpty()) {
            resp.put("lat", Double.parseDouble(String.valueOf(meta.get("lat"))));
            resp.put("lng", Double.parseDouble(String.valueOf(meta.get("lng"))));
            if (meta.containsKey("speed_kmh")) {
                resp.put("speed_kmh", Double.parseDouble(String.valueOf(meta.get("speed_kmh"))));
            }
            if (meta.containsKey("updated_at")) {
                resp.put("updated_at", Instant.ofEpochMilli(Long.parseLong(String.valueOf(meta.get("updated_at")))));
            }
        }
        return resp;
    }

    public boolean isRiderOnline(UUID riderId) {
        return Boolean.TRUE.equals(redisTemplate.hasKey(LocationRedisKeys.riderOnline(riderId.toString())));
    }

    /**
     * Queries Redis GEO for nearest riders within radiusKm, then filters strictly by
     * live 60s TTL heartbeat key so riders silent for >60s are skipped immediately.
     */
    public List<LocationDtos.NearbyRider> findNearestOnlineRiders(double lat, double lng, double radiusKm, int limit) {
        int geoFetchLimit = Math.max(limit * 2, 250);
        Circle area = new Circle(new Point(lng, lat), new Distance(radiusKm, Metrics.KILOMETERS));
        RedisGeoCommands.GeoRadiusCommandArgs args = RedisGeoCommands.GeoRadiusCommandArgs
                .newGeoRadiusArgs()
                .includeDistance()
                .sortAscending()
                .limit(geoFetchLimit);

        GeoResults<RedisGeoCommands.GeoLocation<String>> geoResults =
                redisTemplate.opsForGeo().radius(LocationRedisKeys.RIDERS_GEO, area, args);

        if (geoResults == null || geoResults.getContent().isEmpty()) {
            return List.of();
        }

        List<GeoResult<RedisGeoCommands.GeoLocation<String>>> candidates = geoResults.getContent();

        // Pipeline EXISTS rider:online:<id> checks in one round-trip
        List<Object> onlineFlags = redisTemplate.executePipelined((RedisCallback<Object>) conn -> {
            for (var c : candidates) {
                String riderId = c.getContent().getName();
                conn.keyCommands().exists(LocationRedisKeys.riderOnline(riderId).getBytes(StandardCharsets.UTF_8));
            }
            return null;
        });

        List<LocationDtos.NearbyRider> onlineRiders = new ArrayList<>();
        for (int i = 0; i < candidates.size() && onlineRiders.size() < limit; i++) {
            Object flag = i < onlineFlags.size() ? onlineFlags.get(i) : null;
            boolean online = Boolean.TRUE.equals(flag) || (flag instanceof Number n && n.longValue() > 0);
            if (!online) continue;
            var content = candidates.get(i);
            try {
                UUID riderId = UUID.fromString(content.getContent().getName());
                double distKm = content.getDistance() != null ? content.getDistance().getValue() : 0.0;
                onlineRiders.add(new LocationDtos.NearbyRider(riderId, Math.round(distKm * 1000.0) / 1000.0));
            } catch (IllegalArgumentException ignored) {}
        }
        return onlineRiders;
    }

    public void trackActiveOrderForRider(UUID riderId, UUID orderId) {
        redisTemplate.opsForSet().add(LocationRedisKeys.riderActiveOrders(riderId.toString()), orderId.toString());
    }

    public void untrackActiveOrderForRider(UUID riderId, UUID orderId) {
        redisTemplate.opsForSet().remove(LocationRedisKeys.riderActiveOrders(riderId.toString()), orderId.toString());
    }

    /**
     * Background sweeper: evicts any rider silent for more than offlineTimeoutSeconds (60s)
     * from Redis GEO and marks them offline in PostgreSQL.
     */
    @Scheduled(fixedDelayString = "${app.location.sweeper-interval-ms:5000}")
    public void evictOfflineRiders() {
        long cutoffMs = Instant.now().toEpochMilli() - (properties.getLocation().getOfflineTimeoutSeconds() * 1000L);
        Set<String> staleRiderIds = redisTemplate.opsForZSet()
                .rangeByScore(LocationRedisKeys.RIDERS_HEARTBEAT, Double.NEGATIVE_INFINITY, cutoffMs);

        if (staleRiderIds == null || staleRiderIds.isEmpty()) {
            return;
        }

        byte[] geoKey = LocationRedisKeys.RIDERS_GEO.getBytes(StandardCharsets.UTF_8);
        byte[] hbKey = LocationRedisKeys.RIDERS_HEARTBEAT.getBytes(StandardCharsets.UTF_8);

        redisTemplate.executePipelined((RedisCallback<Object>) conn -> {
            for (String riderId : staleRiderIds) {
                byte[] member = riderId.getBytes(StandardCharsets.UTF_8);
                conn.zSetCommands().zRem(geoKey, member);
                conn.zSetCommands().zRem(hbKey, member);
                conn.keyCommands().del(LocationRedisKeys.riderOnline(riderId).getBytes(StandardCharsets.UTF_8));
            }
            return null;
        });

        // Update Postgres offline status in batch only on offline transition (not per ping)
        List<Object[]> batchArgs = new ArrayList<>();
        for (String riderId : staleRiderIds) {
            try {
                batchArgs.add(new Object[]{UUID.fromString(riderId)});
            } catch (IllegalArgumentException ignored) {}
        }
        if (!batchArgs.isEmpty()) {
            try {
                jdbcTemplate.batchUpdate(
                        "UPDATE riders SET is_online = FALSE, updated_at = NOW() WHERE id = ?",
                        batchArgs
                );
                log.info("Evicted {} silent riders (> {}s without ping)", batchArgs.size(),
                        properties.getLocation().getOfflineTimeoutSeconds());
            } catch (Exception e) {
                log.warn("Failed to mark stale riders offline in DB: {}", e.getMessage());
            }
        }
    }

    private double computeSmoothedSpeed(String riderIdStr, double lat, double lng, long nowMs, Double reportedSpeed) {
        if (reportedSpeed != null && reportedSpeed > 0.5) {
            return Math.round(GeoUtils.clampSpeedKmh(reportedSpeed) * 10.0) / 10.0;
        }
        try {
            Map<Object, Object> prev = redisTemplate.opsForHash().entries(LocationRedisKeys.riderMeta(riderIdStr));
            if (prev != null && prev.containsKey("lat") && prev.containsKey("lng") && prev.containsKey("updated_at")) {
                double prevLat = Double.parseDouble(String.valueOf(prev.get("lat")));
                double prevLng = Double.parseDouble(String.valueOf(prev.get("lng")));
                long prevMs = Long.parseLong(String.valueOf(prev.get("updated_at")));
                double prevSpeed = prev.containsKey("speed_kmh")
                        ? Double.parseDouble(String.valueOf(prev.get("speed_kmh")))
                        : GeoUtils.DEFAULT_SPEED_KMH;

                double elapsedHours = (nowMs - prevMs) / 3_600_000.0;
                if (elapsedHours > 0.0002) { // > ~0.7s
                    double movedKm = GeoUtils.haversineKm(prevLat, prevLng, lat, lng);
                    if (movedKm > 0.005) { // > 5m movement
                        double instantSpeed = GeoUtils.clampSpeedKmh(movedKm / elapsedHours);
                        double ema = 0.4 * instantSpeed + 0.6 * prevSpeed;
                        return Math.round(GeoUtils.clampSpeedKmh(ema) * 10.0) / 10.0;
                    }
                }
                return Math.round(GeoUtils.clampSpeedKmh(prevSpeed) * 10.0) / 10.0;
            }
        } catch (Exception ignored) {}
        return GeoUtils.DEFAULT_SPEED_KMH;
    }
}

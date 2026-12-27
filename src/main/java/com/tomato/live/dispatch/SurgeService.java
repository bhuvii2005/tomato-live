package com.tomato.live.dispatch;

import com.tomato.live.common.GeoUtils;
import com.tomato.live.locations.RiderLocationService;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bonus Feature: Surge-Aware Assignment & Dynamic Zone Pricing.
 * Computes live demand (unassigned READY orders) vs. supply (available nearby online riders)
 * per ~5 km spatial grid cell, pipelines Redis updates, and caches zone snapshots briefly
 * in memory to avoid redundant WAN round-trips during order bursts.
 */
@Service
public class SurgeService {

    private static final long CACHE_TTL_MS = 3000L;

    private final StringRedisTemplate redisTemplate;
    private final JdbcTemplate jdbcTemplate;
    private final RiderLocationService locationService;
    private final ConcurrentHashMap<String, CachedSurge> zoneCache = new ConcurrentHashMap<>();

    private record CachedSurge(ZoneSurgeInfo info, long expiresAtMs) {}

    public SurgeService(StringRedisTemplate redisTemplate,
                        JdbcTemplate jdbcTemplate,
                        RiderLocationService locationService) {
        this.redisTemplate = redisTemplate;
        this.jdbcTemplate = jdbcTemplate;
        this.locationService = locationService;
    }

    public record ZoneSurgeInfo(
            String zoneKey,
            int readyDemand,
            int nearbyOnlineSupply,
            double demandSupplyRatio,
            BigDecimal surgeMultiplier,
            boolean surging
    ) {}

    public ZoneSurgeInfo evaluateZoneCached(double lat, double lng) {
        String zone = GeoUtils.surgeZoneKey(lat, lng);
        long now = System.currentTimeMillis();
        CachedSurge cached = zoneCache.get(zone);
        if (cached != null && cached.expiresAtMs() > now) {
            return cached.info();
        }
        return evaluateZone(lat, lng);
    }

    public ZoneSurgeInfo evaluateZone(double lat, double lng) {
        String zone = GeoUtils.surgeZoneKey(lat, lng);

        // Count READY unassigned orders within ~5km bounding box
        Integer demandCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM orders WHERE status = 'READY' AND rider_id IS NULL " +
                        "AND ABS(pickup_lat - ?) <= 0.045 AND ABS(pickup_lng - ?) <= 0.045",
                Integer.class, lat, lng
        );
        int demand = demandCount != null ? demandCount : 0;

        int supply = locationService.findNearestOnlineRiders(lat, lng, 5.0, 500).size();
        double ratio = (supply == 0) ? (demand > 0 ? 5.0 : 0.0) : ((double) demand / supply);

        double rawMult = 1.0;
        if (ratio > 1.5) {
            rawMult = Math.min(2.5, 1.0 + 0.25 * (ratio - 1.5));
        }
        BigDecimal multiplier = BigDecimal.valueOf(rawMult).setScale(2, RoundingMode.HALF_UP);
        double roundedRatio = Math.round(ratio * 100.0) / 100.0;

        // Single pipelined Redis RTT instead of 3 sequential commands
        try {
            byte[] multKey = ("surge:multiplier:" + zone).getBytes(StandardCharsets.UTF_8);
            byte[] zoneKey = ("surge:zone:" + zone).getBytes(StandardCharsets.UTF_8);
            byte[] multVal = multiplier.toPlainString().getBytes(StandardCharsets.UTF_8);
            Map<byte[], byte[]> hash = Map.of(
                    "demand".getBytes(StandardCharsets.UTF_8), String.valueOf(demand).getBytes(StandardCharsets.UTF_8),
                    "supply".getBytes(StandardCharsets.UTF_8), String.valueOf(supply).getBytes(StandardCharsets.UTF_8),
                    "ratio".getBytes(StandardCharsets.UTF_8), String.valueOf(roundedRatio).getBytes(StandardCharsets.UTF_8),
                    "multiplier".getBytes(StandardCharsets.UTF_8), multVal
            );
            redisTemplate.executePipelined((RedisCallback<Object>) conn -> {
                conn.stringCommands().setEx(multKey, 60, multVal);
                conn.hashCommands().hMSet(zoneKey, hash);
                conn.keyCommands().expire(zoneKey, 300);
                return null;
            });
        } catch (Exception ignored) {}

        ZoneSurgeInfo info = new ZoneSurgeInfo(zone, demand, supply, roundedRatio, multiplier, rawMult > 1.0);
        zoneCache.put(zone, new CachedSurge(info, System.currentTimeMillis() + CACHE_TTL_MS));
        return info;
    }

    public List<Map<String, Object>> listActiveSurgeZones() {
        Set<String> keys = redisTemplate.keys("surge:zone:*");
        if (keys == null || keys.isEmpty()) return List.of();
        List<Map<String, Object>> zones = new ArrayList<>();
        for (String key : keys) {
            Map<Object, Object> data = redisTemplate.opsForHash().entries(key);
            if (data != null && !data.isEmpty()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("zone", key.replace("surge:zone:", ""));
                data.forEach((k, v) -> item.put(String.valueOf(k), String.valueOf(v)));
                zones.add(item);
            }
        }
        return zones;
    }
}

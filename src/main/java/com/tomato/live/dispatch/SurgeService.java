package com.tomato.live.dispatch;

import com.tomato.live.common.GeoUtils;
import com.tomato.live.locations.RiderLocationService;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.*;

/**
 * Bonus Feature: Surge-Aware Assignment & Dynamic Zone Pricing.
 * Computes live demand (unassigned READY orders) vs. supply (available nearby online riders)
 * per ~5 km spatial grid cell and caches surge multipliers in Redis.
 */
@Service
public class SurgeService {

    private final StringRedisTemplate redisTemplate;
    private final JdbcTemplate jdbcTemplate;
    private final RiderLocationService locationService;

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

    public ZoneSurgeInfo evaluateZone(double lat, double lng) {
        String zone = GeoUtils.surgeZoneKey(lat, lng);

        // Count READY unassigned orders within ~5km bounding box
        Integer demandCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM orders WHERE status = 'READY' AND rider_id IS NULL " +
                        "AND ABS(pickup_lat - ?) <= 0.045 AND ABS(pickup_lng - ?) <= 0.045",
                Integer.class, lat, lng
        );
        int demand = demandCount != null ? demandCount : 0;

        int supply = locationService.findNearestOnlineRiders(lat, lng, 5.0, 100).size();
        double ratio = (supply == 0) ? (demand > 0 ? 5.0 : 0.0) : ((double) demand / supply);

        double rawMult = 1.0;
        if (ratio > 1.5) {
            rawMult = Math.min(2.5, 1.0 + 0.25 * (ratio - 1.5));
        }
        BigDecimal multiplier = BigDecimal.valueOf(rawMult).setScale(2, RoundingMode.HALF_UP);

        try {
            redisTemplate.opsForValue().set("surge:multiplier:" + zone, multiplier.toPlainString(), Duration.ofSeconds(60));
            redisTemplate.opsForHash().putAll("surge:zone:" + zone, Map.of(
                    "demand", String.valueOf(demand),
                    "supply", String.valueOf(supply),
                    "ratio", String.valueOf(Math.round(ratio * 100.0) / 100.0),
                    "multiplier", multiplier.toPlainString()
            ));
            redisTemplate.expire("surge:zone:" + zone, Duration.ofMinutes(5));
        } catch (Exception ignored) {}

        return new ZoneSurgeInfo(zone, demand, supply, Math.round(ratio * 100.0) / 100.0, multiplier, rawMult > 1.0);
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

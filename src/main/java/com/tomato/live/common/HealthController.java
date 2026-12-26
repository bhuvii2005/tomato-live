package com.tomato.live.common;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.data.redis.connection.RedisConnectionCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@Tag(name = "Health", description = "Service liveness and dependency health")
public class HealthController {

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;

    public HealthController(JdbcTemplate jdbcTemplate, StringRedisTemplate redisTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
    }

    @GetMapping("/health")
    @Operation(summary = "Check API, PostgreSQL, and Redis health")
    public ResponseEntity<Map<String, Object>> health() {
        String dbStatus = "ok";
        String redisStatus = "ok";
        boolean healthy = true;

        try {
            jdbcTemplate.queryForObject("SELECT 1", Integer.class);
        } catch (Exception e) {
            dbStatus = "error: " + e.getMessage();
            healthy = false;
        }

        try {
            String pong = redisTemplate.execute((RedisCallback<String>) RedisConnectionCommands::ping);
            if (!"PONG".equalsIgnoreCase(pong)) {
                redisStatus = "unexpected: " + pong;
                healthy = false;
            }
        } catch (Exception e) {
            redisStatus = "error: " + e.getMessage();
            healthy = false;
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", healthy ? "ok" : "degraded");
        body.put("postgres", dbStatus);
        body.put("redis", redisStatus);
        body.put("timestamp", Instant.now().toString());
        return healthy ? ResponseEntity.ok(body) : ResponseEntity.status(503).body(body);
    }
}

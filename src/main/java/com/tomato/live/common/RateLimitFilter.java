package com.tomato.live.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.config.AppProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Bonus Feature: Distributed Redis Rate Limiter.
 * Uses an atomic Lua fixed-window counter per actor (JWT sub or IP) and route bucket.
 * Emits standard X-RateLimit-* headers and returns 429 in the consistent ErrorResponse envelope.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private static final DefaultRedisScript<List> RATE_LIMIT_SCRIPT = new DefaultRedisScript<>(
            "local current = redis.call('INCR', KEYS[1]) " +
                    "if current == 1 then redis.call('EXPIRE', KEYS[1], tonumber(ARGV[1])) end " +
                    "local ttl = redis.call('TTL', KEYS[1]) " +
                    "if ttl < 0 then redis.call('EXPIRE', KEYS[1], tonumber(ARGV[1])); ttl = tonumber(ARGV[1]) end " +
                    "return {current, ttl}",
            List.class
    );

    private final AppProperties properties;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public RateLimitFilter(AppProperties properties,
                           StringRedisTemplate redisTemplate,
                           ObjectMapper objectMapper) {
        this.properties = properties;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!properties.getRateLimit().isEnabled()) return true;
        String path = request.getRequestURI();
        return path.equals("/")
                || path.equals("/error")
                || path.startsWith("/health")
                || path.startsWith("/actuator")
                || path.startsWith("/docs")
                || path.startsWith("/api-docs")
                || path.startsWith("/v3/api-docs")
                || path.equals("/swagger-ui.html")
                || path.startsWith("/swagger-ui")
                || path.startsWith("/webjars")
                || path.startsWith("/api/eval/")
                || path.equals("/api/payments/webhook");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String path = request.getRequestURI();
        String bucket;
        int limit;

        if (path.contains("/location")) {
            bucket = "location";
            limit = properties.getRateLimit().getLocationRequestsPerMinute();
        } else if (path.startsWith("/api/support/")) {
            bucket = "support";
            limit = properties.getRateLimit().getSupportRequestsPerMinute();
        } else if (path.startsWith("/api/auth/")) {
            bucket = "auth";
            limit = properties.getRateLimit().getAuthRequestsPerMinute();
        } else {
            bucket = "default";
            limit = properties.getRateLimit().getDefaultRequestsPerMinute();
        }

        String actorKey = resolveActorKey(request);
        String redisKey = "ratelimit:" + bucket + ":" + actorKey;

        try {
            @SuppressWarnings("unchecked")
            List<Object> result = redisTemplate.execute(RATE_LIMIT_SCRIPT, List.of(redisKey), "60");
            if (result != null && result.size() >= 2) {
                long count = ((Number) result.get(0)).longValue();
                long ttl = Math.max(1L, ((Number) result.get(1)).longValue());
                long remaining = Math.max(0L, limit - count);

                response.setHeader("X-RateLimit-Limit", String.valueOf(limit));
                response.setHeader("X-RateLimit-Remaining", String.valueOf(remaining));
                response.setHeader("X-RateLimit-Reset", String.valueOf(ttl));

                if (count > limit) {
                    response.setStatus(429);
                    response.setHeader("Retry-After", String.valueOf(ttl));
                    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                    String reqId = "req_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                    objectMapper.writeValue(response.getWriter(), ErrorResponse.of(
                            "RATE_LIMIT_EXCEEDED",
                            "Too many requests. Please retry after " + ttl + " seconds.",
                            Map.of("bucket", bucket, "limit_per_minute", limit, "retry_after_seconds", ttl),
                            reqId
                    ));
                    return;
                }
            }
        } catch (Exception ignored) {
            // Fail open on transient Redis error so traffic is not unnecessarily dropped
        }

        filterChain.doFilter(request, response);
    }

    private String resolveActorKey(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof AuthenticatedUser user) {
            return "user:" + user.id();
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return "ip:" + forwarded.split(",")[0].trim();
        }
        return "ip:" + request.getRemoteAddr();
    }
}

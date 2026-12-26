package com.tomato.live.config;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Normalizes cloud platform environment variables (Railway, Render, Neon, Upstash, Fly.io)
 * before Spring initializes DataSource / Flyway / Redis:
 *  - Converts `postgresql://user:pass@host:port/db?...` -> JDBC URL + username + password
 *  - Maps `REDIS_URL` (`redis://...` or TLS `rediss://...`) -> `spring.data.redis.url`
 */
public class CloudEnvNormalizer implements EnvironmentPostProcessor {

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> overrides = new LinkedHashMap<>();

        String rawDbUrl = environment.getProperty("DATABASE_URL");
        if (rawDbUrl != null && (rawDbUrl.startsWith("postgres://") || rawDbUrl.startsWith("postgresql://"))) {
            try {
                URI uri = URI.create(rawDbUrl);
                String host = uri.getHost();
                int port = uri.getPort() > 0 ? uri.getPort() : 5432;
                String path = uri.getPath();
                String query = uri.getRawQuery();

                StringBuilder jdbc = new StringBuilder("jdbc:postgresql://")
                        .append(host).append(":").append(port).append(path);
                if (query != null && !query.isBlank()) {
                    jdbc.append("?").append(query);
                }
                overrides.put("spring.datasource.url", jdbc.toString());

                String userInfo = uri.getRawUserInfo();
                if (userInfo != null && !userInfo.isBlank()) {
                    int sep = userInfo.indexOf(':');
                    if (sep >= 0) {
                        overrides.put("spring.datasource.username",
                                URLDecoder.decode(userInfo.substring(0, sep), StandardCharsets.UTF_8));
                        overrides.put("spring.datasource.password",
                                URLDecoder.decode(userInfo.substring(sep + 1), StandardCharsets.UTF_8));
                    } else {
                        overrides.put("spring.datasource.username",
                                URLDecoder.decode(userInfo, StandardCharsets.UTF_8));
                    }
                }
            } catch (Exception ignored) {
                // Fall back to Spring's default property binding if URL is non-standard
            }
        }

        String redisUrl = environment.getProperty("REDIS_URL");
        if (redisUrl != null && !redisUrl.isBlank()) {
            overrides.put("spring.data.redis.url", redisUrl.trim());
        }

        if (!overrides.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource("cloudEnvNormalized", overrides));
        }
    }
}

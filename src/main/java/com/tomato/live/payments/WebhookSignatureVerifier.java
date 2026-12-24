package com.tomato.live.payments;

import com.tomato.live.common.ApiException;
import com.tomato.live.config.AppProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Verifies Stripe-style webhook signatures:
 *   X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>
 */
@Component
public class WebhookSignatureVerifier {

    private final AppProperties properties;

    public WebhookSignatureVerifier(AppProperties properties) {
        this.properties = properties;
    }

    public void verify(String signatureHeader, byte[] rawBody) {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "MISSING_WEBHOOK_SIGNATURE",
                    "Missing X-Signature header");
        }

        Long timestamp = null;
        List<String> v1Signatures = new ArrayList<>();

        for (String part : signatureHeader.split(",")) {
            String trimmed = part.trim();
            int eq = trimmed.indexOf('=');
            if (eq <= 0 || eq >= trimmed.length() - 1) continue;
            String key = trimmed.substring(0, eq).trim();
            String value = trimmed.substring(eq + 1).trim();
            if ("t".equals(key)) {
                try {
                    timestamp = Long.parseLong(value);
                } catch (NumberFormatException e) {
                    throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_WEBHOOK_SIGNATURE",
                            "Malformed timestamp in X-Signature header");
                }
            } else if ("v1".equals(key)) {
                v1Signatures.add(value.toLowerCase());
            }
        }

        if (timestamp == null || v1Signatures.isEmpty()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_WEBHOOK_SIGNATURE",
                    "X-Signature header must include t=<unix> and v1=<hmac>");
        }

        long nowSec = Instant.now().getEpochSecond();
        long tolerance = properties.getWebhook().getToleranceSeconds();
        if (Math.abs(nowSec - timestamp) > tolerance) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "WEBHOOK_TIMESTAMP_EXPIRED",
                    "Webhook timestamp is outside the allowed tolerance window (" + tolerance + "s)");
        }

        String expectedHex = computeHmacSha256Hex(properties.getWebhook().getSecret(), timestamp, rawBody);
        byte[] expectedBytes = expectedHex.getBytes(StandardCharsets.UTF_8);

        boolean matched = false;
        for (String candidate : v1Signatures) {
            if (MessageDigest.isEqual(expectedBytes, candidate.getBytes(StandardCharsets.UTF_8))) {
                matched = true;
                break;
            }
        }

        if (!matched) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_WEBHOOK_SIGNATURE",
                    "Webhook HMAC signature verification failed");
        }
    }

    public static String computeHmacSha256Hex(String secret, long timestamp, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            mac.update(rawBody);
            byte[] hash = mac.doFinal();
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", e);
        }
    }
}

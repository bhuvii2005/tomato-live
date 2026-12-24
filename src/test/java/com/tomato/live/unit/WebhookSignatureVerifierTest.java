package com.tomato.live.unit;

import com.tomato.live.common.ApiException;
import com.tomato.live.config.AppProperties;
import com.tomato.live.payments.WebhookSignatureVerifier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class WebhookSignatureVerifierTest {

    private static final String SECRET = "whsec_aiopen_r2_test";
    private WebhookSignatureVerifier verifier;

    @BeforeEach
    void setUp() {
        AppProperties props = new AppProperties();
        props.getWebhook().setSecret(SECRET);
        props.getWebhook().setToleranceSeconds(300);
        verifier = new WebhookSignatureVerifier(props);
    }

    @Test
    void acceptsValidSignature() {
        byte[] body = "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"123\",\"amount\":250}}"
                .getBytes(StandardCharsets.UTF_8);
        long now = Instant.now().getEpochSecond();
        String sig = "t=" + now + ",v1=" + WebhookSignatureVerifier.computeHmacSha256Hex(SECRET, now, body);
        assertDoesNotThrow(() -> verifier.verify(sig, body));
    }

    @Test
    void rejectsForgedSignatureAndTamperedBody() {
        byte[] body = "{\"id\":\"evt_1\",\"amount\":250}".getBytes(StandardCharsets.UTF_8);
        byte[] tampered = "{\"id\":\"evt_1\",\"amount\":999}".getBytes(StandardCharsets.UTF_8);
        long now = Instant.now().getEpochSecond();
        String sig = "t=" + now + ",v1=" + WebhookSignatureVerifier.computeHmacSha256Hex(SECRET, now, body);

        ApiException ex = assertThrows(ApiException.class, () -> verifier.verify(sig, tampered));
        assertEquals("INVALID_WEBHOOK_SIGNATURE", ex.getCode());

        ApiException forged = assertThrows(ApiException.class,
                () -> verifier.verify("t=" + now + ",v1=deadbeef", body));
        assertEquals("INVALID_WEBHOOK_SIGNATURE", forged.getCode());
    }

    @Test
    void rejectsReplayedOldTimestamp() {
        byte[] body = "{\"id\":\"evt_old\"}".getBytes(StandardCharsets.UTF_8);
        long oldTimestamp = Instant.now().getEpochSecond() - 600;
        String sig = "t=" + oldTimestamp + ",v1=" + WebhookSignatureVerifier.computeHmacSha256Hex(SECRET, oldTimestamp, body);

        ApiException ex = assertThrows(ApiException.class, () -> verifier.verify(sig, body));
        assertEquals("WEBHOOK_TIMESTAMP_EXPIRED", ex.getCode());
    }

    @Test
    void rejectsMissingHeader() {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        ApiException ex = assertThrows(ApiException.class, () -> verifier.verify(null, body));
        assertEquals("MISSING_WEBHOOK_SIGNATURE", ex.getCode());
    }
}

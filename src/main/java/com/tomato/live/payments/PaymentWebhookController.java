package com.tomato.live.payments;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/payments")
@Tag(name = "Payments", description = "HMAC-signed payment webhooks with replay protection and idempotency")
public class PaymentWebhookController {

    private final PaymentWebhookService webhookService;

    public PaymentWebhookController(PaymentWebhookService webhookService) {
        this.webhookService = webhookService;
    }

    @PostMapping("/webhook")
    @Operation(summary = "Receive signed payment webhook (X-Signature: t=<unix>,v1=<hex HMAC-SHA256>)")
    public ResponseEntity<Map<String, Object>> handleWebhook(
            @Parameter(description = "Signature header formatted as t=<unix seconds>,v1=<hex HMAC-SHA256>")
            @RequestHeader(value = "X-Signature", required = false) String signature,
            @RequestBody(required = false) byte[] rawBody) {
        return ResponseEntity.ok(webhookService.processWebhook(signature, rawBody != null ? rawBody : new byte[0]));
    }
}

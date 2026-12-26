package com.tomato.live.support;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.SecurityContextHelper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@Tag(name = "AI Support & Ops Delays", description = "Grounded tool-calling support Q&A and ops delay classification")
public class SupportController {

    private final SupportService supportService;

    public SupportController(SupportService supportService) {
        this.supportService = supportService;
    }

    public record SupportAskRequest(
            @JsonAlias({"orderId"}) UUID orderId,
            @NotBlank @JsonAlias({"query", "message", "prompt"}) String question
    ) {}

    @PostMapping("/api/support/ask")
    @Operation(summary = "Ask grounded questions about an order and classify any delay reason for ops")
    public ResponseEntity<Map<String, Object>> ask(@Valid @RequestBody SupportAskRequest req) {
        AuthenticatedUser actor = SecurityContextHelper.requireCurrentUser();
        return ResponseEntity.ok(supportService.ask(actor, req.orderId(), req.question()));
    }

    @GetMapping("/api/ops/delays")
    @Operation(summary = "Inspect ops delay classifications logged by AI support (admin)")
    public ResponseEntity<Map<String, Object>> getOpsDelays() {
        AuthenticatedUser actor = SecurityContextHelper.requireCurrentUser();
        return ResponseEntity.ok(supportService.getOpsDelaySummary(actor));
    }
}

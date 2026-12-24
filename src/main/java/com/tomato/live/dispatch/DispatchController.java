package com.tomato.live.dispatch;

import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.Role;
import com.tomato.live.auth.SecurityContextHelper;
import com.tomato.live.common.ApiException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@Tag(name = "Dispatch & Offers", description = "Rider dispatch offers, lock-safe acceptance, and surge ops visibility")
public class DispatchController {

    private final OfferAcceptService offerAcceptService;
    private final SurgeService surgeService;

    public DispatchController(OfferAcceptService offerAcceptService, SurgeService surgeService) {
        this.offerAcceptService = offerAcceptService;
        this.surgeService = surgeService;
    }

    @GetMapping("/api/riders/{id}/offers")
    @Operation(summary = "List active pending dispatch offers for a rider (Test Hook)")
    public ResponseEntity<Map<String, Object>> getOffers(@PathVariable UUID id) {
        AuthenticatedUser actor = SecurityContextHelper.requireCurrentUser();
        return ResponseEntity.ok(offerAcceptService.getOffersForRider(actor, id));
    }

    @PostMapping("/api/riders/{id}/offers/{offerId}/accept")
    @Operation(summary = "Atomically accept a dispatch offer (row-locked, zero double assignment)")
    public ResponseEntity<Map<String, Object>> acceptOffer(@PathVariable UUID id, @PathVariable UUID offerId) {
        AuthenticatedUser actor = SecurityContextHelper.requireCurrentUser();
        return ResponseEntity.ok(offerAcceptService.acceptOffer(actor, id, offerId));
    }

    @PostMapping("/api/riders/{id}/offers/{offerId}/decline")
    @Operation(summary = "Decline a pending dispatch offer and immediately re-dispatch to the next rider")
    public ResponseEntity<Map<String, Object>> declineOffer(@PathVariable UUID id, @PathVariable UUID offerId) {
        AuthenticatedUser actor = SecurityContextHelper.requireCurrentUser();
        return ResponseEntity.ok(offerAcceptService.declineOffer(actor, id, offerId));
    }

    @GetMapping("/api/ops/surge")
    @Operation(summary = "Inspect live zone demand/supply ratios and surge multipliers (Bonus)")
    public ResponseEntity<Map<String, Object>> getSurgeZones() {
        AuthenticatedUser actor = SecurityContextHelper.requireCurrentUser();
        if (actor.role() != Role.ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Only admins can access ops surge metrics");
        }
        return ResponseEntity.ok(Map.of("zones", surgeService.listActiveSurgeZones()));
    }
}

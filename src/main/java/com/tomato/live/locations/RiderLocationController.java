package com.tomato.live.locations;

import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.SecurityContextHelper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
@Tag(name = "Rider Locations", description = "High-frequency 5s rider GPS ingestion on Redis GEO with 60s offline detection")
public class RiderLocationController {

    private final RiderLocationService locationService;

    public RiderLocationController(RiderLocationService locationService) {
        this.locationService = locationService;
    }

    @PostMapping("/{id}/location")
    @Operation(summary = "Ingest rider GPS ping (Redis GEO + 60s heartbeat + live SSE tracking update)")
    public ResponseEntity<LocationDtos.LocationPingResponse> updateLocation(
            @PathVariable UUID id,
            @Valid @RequestBody LocationDtos.LocationPingRequest req) {
        AuthenticatedUser actor = SecurityContextHelper.requireCurrentUser();
        return ResponseEntity.ok(locationService.ingestLocation(actor, id, req));
    }

    @GetMapping("/{id}/location")
    @Operation(summary = "Inspect a rider's current online status and last known GPS coordinates")
    public ResponseEntity<Map<String, Object>> getLocation(@PathVariable UUID id) {
        SecurityContextHelper.requireCurrentUser();
        return ResponseEntity.ok(locationService.getRiderLocationState(id));
    }
}

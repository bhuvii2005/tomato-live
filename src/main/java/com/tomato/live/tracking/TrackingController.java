package com.tomato.live.tracking;

import com.tomato.live.auth.AuthenticatedUser;
import com.tomato.live.auth.SecurityContextHelper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "Live Tracking (SSE)", description = "Realtime Server-Sent Events stream for rider movement, status changes, and dynamic ETA")
public class TrackingController {

    private final SseTrackingService sseTrackingService;

    public TrackingController(SseTrackingService sseTrackingService) {
        this.sseTrackingService = sseTrackingService;
    }

    @GetMapping(value = "/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Subscribe to live SSE stream for an order (supports Bearer header or ?token= query param)")
    public SseEmitter trackOrder(@PathVariable UUID id, HttpServletResponse response) {
        // Prevent Nginx / Render / reverse proxies from buffering SSE frames
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");
        AuthenticatedUser actor = SecurityContextHelper.requireCurrentUser();
        return sseTrackingService.subscribe(actor, id);
    }
}

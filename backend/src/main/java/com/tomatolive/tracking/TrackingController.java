package com.tomatolive.tracking;

import com.tomatolive.auth.JwtPrincipal;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
public class TrackingController {

    private final SseTrackingService sseTrackingService;

    public TrackingController(SseTrackingService sseTrackingService) {
        this.sseTrackingService = sseTrackingService;
    }

    @GetMapping(value = "/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter trackOrder(@PathVariable UUID id, @AuthenticationPrincipal JwtPrincipal principal) {
        return sseTrackingService.subscribe(id, principal);
    }
}

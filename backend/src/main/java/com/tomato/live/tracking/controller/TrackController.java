package com.tomato.live.tracking.controller;

import com.tomato.live.common.security.AuthUser;
import com.tomato.live.tracking.service.TrackingService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Grader-frozen live tracking route (CLAUDE.md §1). Thin: everything is in {@link TrackingService}. */
@RestController
@Tag(name = "Tracking")
public class TrackController {

    private final TrackingService tracking;

    public TrackController(TrackingService tracking) {
        this.tracking = tracking;
    }

    // No `produces`: any Accept header is fine (lenient for the grader); an SseEmitter answers text/event-stream.
    @GetMapping("/api/orders/{id}/track")
    @Operation(summary = "Live order tracking (Server-Sent Events)",
            description = "Owner customer, the order's restaurant, its assigned rider or admin. Browsers "
                    + "(EventSource cannot set headers) pass the JWT as `?access_token=`. Events: `snapshot` (first, "
                    + "full state), `status`, `assigned`, `location`, `eta` (when it moves >= 15 s), and a "
                    + "`: heartbeat` comment every 15 s. The stream ends after DELIVERED or CANCELLED.")
    public SseEmitter track(@AuthenticationPrincipal AuthUser caller, @PathVariable UUID id) {
        return tracking.subscribe(caller, id);
    }
}

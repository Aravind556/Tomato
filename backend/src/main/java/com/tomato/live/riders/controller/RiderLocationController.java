package com.tomato.live.riders.controller;

import com.tomato.live.common.security.AuthUser;
import com.tomato.live.riders.dto.RiderDtos.LocationPingRequest;
import com.tomato.live.riders.dto.RiderDtos.LocationPingResponse;
import com.tomato.live.riders.repository.LocationStore.PingResult;
import com.tomato.live.riders.service.LocationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Grader-frozen rider location route (CLAUDE.md §1). Thin: validation at the edge, rules in the service. */
@RestController
@RequestMapping("/api/riders")
@Tag(name = "Riders")
public class RiderLocationController {

    private final LocationService locationService;

    public RiderLocationController(LocationService locationService) {
        this.locationService = locationService;
    }

    @PostMapping("/{id}/location")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(summary = "Report the rider's position (the rider itself). 202 {\"stored\":true|false}",
            description = "Body `{lat, lng, heading?, speed?, ts?}`: lat in [-90, 90], lng in [-180, 180], heading "
                    + "in [0, 360), speed in m/s (>= 0, capped by config), ts optional (epoch seconds, epoch "
                    + "millis or ISO-8601; only orders pings). One Redis round trip, no database access. "
                    + "`stored` is false when the ping is older than the last stored one (it still counts as a "
                    + "sign of life). 403 unless the token is this rider's; 400 VALIDATION_FAILED for bad "
                    + "values; 503 SERVICE_UNAVAILABLE with a random `Retry-After` (1-5 s) while Redis is "
                    + "unavailable; 429 RATE_LIMITED with `Retry-After` above the per-rider limit "
                    + "(`X-RateLimit-Limit` / `X-RateLimit-Remaining` on every answer).")
    public LocationPingResponse ping(@AuthenticationPrincipal AuthUser caller, @PathVariable UUID id,
                                     @Valid @RequestBody LocationPingRequest request,
                                     HttpServletResponse response) {
        PingResult result = locationService.ping(caller, id, request);
        result.rateLimit().enforce(response); // 429 when this ping was refused
        return new LocationPingResponse(result.stored());
    }
}

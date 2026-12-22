package com.tomato.live.riders.controller;

import com.tomato.live.riders.dto.RiderDtos.NearbyResponse;
import com.tomato.live.riders.dto.RiderDtos.NearbyRider;
import com.tomato.live.riders.repository.LocationStore;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Admin demo view of the nearest-rider search dispatch will use (read-only, calls the store directly). */
@RestController
@RequestMapping("/api/admin/riders")
@PreAuthorize("hasRole('ADMIN')")
@Tag(name = "Admin")
public class RiderAdminController {

    static final int DEFAULT_LIMIT = 50;

    private final LocationStore store;

    public RiderAdminController(LocationStore store) {
        this.store = store;
    }

    @GetMapping("/nearby")
    @Operation(summary = "Riders nearest to a point from the live GEO index, closest first (positions only; "
            + "presence and capacity are filtered by dispatch)")
    public NearbyResponse nearby(
            @RequestParam @DecimalMin("-90.0") @DecimalMax("90.0") double lat,
            @RequestParam @DecimalMin("-180.0") @DecimalMax("180.0") double lng,
            @RequestParam(name = "radius_m", defaultValue = "3000") @Min(1) @Max(50_000) int radiusM,
            @RequestParam(defaultValue = "" + DEFAULT_LIMIT) @Min(1) @Max(500) int limit) {
        return new NearbyResponse(store.nearest(lat, lng, radiusM, limit).stream()
                .map(n -> new NearbyRider(n.riderId(), Math.round(n.distanceM() * 10) / 10.0))
                .toList());
    }
}

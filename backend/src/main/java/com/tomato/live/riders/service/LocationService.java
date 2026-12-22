package com.tomato.live.riders.service;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.common.security.AuthUser;
import com.tomato.live.common.security.Role;
import com.tomato.live.riders.dto.RiderDtos.LocationPingRequest;
import com.tomato.live.riders.repository.LocationStore;
import com.tomato.live.riders.repository.LocationStore.PingResult;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * The ping hot path ({@code POST /api/riders/{id}/location}): ownership, the checks Bean Validation cannot do,
 * then ONE Redis round trip. No Postgres access at all, not even a lookup of the rider row (PRD §3.4): a
 * token whose rider no longer exists can only add a ghost to {@code riders:geo}, which dispatch's SQL filter
 * ({@code riders.online}, capacity) drops, and the came-online flush matches nothing for it.
 * Step 6 adds the tracking fan-out for {@link PingResult#activeOrderIds()} here.
 */
@Service
public class LocationService {

    private final LocationStore store;
    private final double maxSpeedMps;

    public LocationService(LocationStore store, AppProperties properties) {
        this.store = store;
        this.maxSpeedMps = properties.riders().pingMaxSpeedMps();
    }

    /**
     * Records one ping. 400 for a speed above the cap or an unparseable {@code ts}; 403 unless the caller is
     * this rider; 503 SERVICE_UNAVAILABLE when Redis is unavailable (never 500).
     */
    public PingResult ping(AuthUser caller, UUID riderId, LocationPingRequest request) {
        if (request.speed() != null && request.speed() > maxSpeedMps) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "Request validation failed",
                    Map.of("fields", List.of(Map.of("field", "speed",
                            "message", "must be at most " + maxSpeedMps + " m/s"))));
        }
        Long tsMs = PingTimestamp.toEpochMillis(request.ts());
        if (caller.role() != Role.RIDER || !caller.id().equals(riderId)) {
            throw new ApiException(ErrorCode.FORBIDDEN, "Only this rider can report its location",
                    Map.of("rider_id", riderId));
        }
        return store.ping(riderId, request.lat(), request.lng(), request.heading(), request.speed(), tsMs);
    }
}

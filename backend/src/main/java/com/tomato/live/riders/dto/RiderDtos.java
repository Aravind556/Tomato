package com.tomato.live.riders.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Request and response bodies of the rider endpoints. All JSON is snake_case (JacksonConfig). */
public final class RiderDtos {

    private RiderDtos() {
    }

    /**
     * {@code POST /api/riders/{id}/location}: {@code {lat, lng, heading?, speed?, ts?}}. Lenient: unknown fields
     * are ignored; {@code latitude}, {@code lon}/{@code longitude}, {@code bearing}, {@code timestamp} are
     * accepted aliases. {@code speed} is m/s (its upper cap is configuration, checked in the service);
     * {@code ts} is epoch seconds, epoch millis or ISO-8601 (see {@code PingTimestamp}).
     */
    public record LocationPingRequest(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") @JsonAlias("latitude") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") @JsonAlias({"lon", "long", "longitude"}) Double lng,
            @DecimalMin("0.0") @DecimalMax(value = "360.0", inclusive = false) @JsonAlias("bearing") Double heading,
            @DecimalMin("0.0") Double speed,
            @Schema(implementation = String.class, example = "1766400000123",
                    description = "Optional. Epoch seconds, epoch milliseconds (number or string) or ISO-8601. "
                            + "Only orders pings; missing = server time.")
            @JsonAlias({"timestamp", "time"}) JsonNode ts) {
    }

    /** 202 body: {@code stored} is false when the ping was older than the last stored one (ignored). */
    public record LocationPingResponse(boolean stored) {
    }

    /** {@code GET /api/admin/riders/nearby}: nearest riders first. */
    public record NearbyResponse(List<NearbyRider> riders) {
    }

    public record NearbyRider(UUID id, double distanceM) {
    }
}

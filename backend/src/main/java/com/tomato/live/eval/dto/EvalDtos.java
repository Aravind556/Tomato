package com.tomato.live.eval.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;

/** Request and response bodies of {@code POST /api/eval/actors} (frozen grader contract, CLAUDE.md §1). */
public final class EvalDtos {

    public static final int MAX_ACTORS = 1000;
    public static final int MAX_RIDER_CAPACITY = 50;

    private EvalDtos() {
    }

    /**
     * {@code {"riders","restaurants","customers","near":{"lat","lng"},"rider_capacity"}}.
     * Counts default to 0 and {@code rider_capacity} to 2 when omitted (D10: accepted 1..50).
     */
    public record EvalActorsRequest(
            @Min(0) @Max(MAX_ACTORS) Integer riders,
            @Min(0) @Max(MAX_ACTORS) Integer restaurants,
            @Min(0) @Max(MAX_ACTORS) Integer customers,
            @Valid Near near,
            @JsonAlias("capacity") @Min(1) @Max(MAX_RIDER_CAPACITY) Integer riderCapacity) {

        public static final int DEFAULT_RIDER_CAPACITY = 2;

        public int riderCount() {
            return riders == null ? 0 : riders;
        }

        public int restaurantCount() {
            return restaurants == null ? 0 : restaurants;
        }

        public int customerCount() {
            return customers == null ? 0 : customers;
        }

        public int capacity() {
            return riderCapacity == null ? DEFAULT_RIDER_CAPACITY : riderCapacity;
        }
    }

    public record Near(
            @NotNull @DecimalMin("-90.0") @DecimalMax("90.0") @JsonAlias("latitude") Double lat,
            @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") @JsonAlias({"lon", "longitude"}) Double lng) {
    }

    /**
     * Exact grader shape:
     * {@code {"riders":[{"id","token","capacity"}],"restaurants":[{"id","token"}],"customers":[{"id","token"}]}}.
     */
    public record EvalActorsResponse(List<RiderActor> riders, List<Actor> restaurants, List<Actor> customers) {
    }

    public record RiderActor(UUID id, String token, int capacity) {
    }

    public record Actor(UUID id, String token) {
    }
}

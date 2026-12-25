package com.tomato.live.tracking.dto;

import com.tomato.live.orders.entity.OrderStatus;
import java.time.Instant;
import java.util.UUID;

/**
 * Step 6 payloads. Two kinds:
 * <ul>
 *   <li>{@link TrackingMessage}: what travels on Redis Pub/Sub {@code order:{id}} between app instances.</li>
 *   <li>The SSE event bodies a client receives on {@code GET /api/orders/{id}/track}; the SSE event name is given
 *       next to each record (CONTEXT.md §3 vocabulary).</li>
 * </ul>
 * All JSON is snake_case (global Jackson config), so {@code speedMps} is {@code speed_mps} on the wire.
 */
public final class TrackingDtos {

    private TrackingDtos() {
    }

    /**
     * One Pub/Sub message on {@code order:{id}}. Fields that do not apply to a {@code type} are null.
     * {@code location} messages are built by {@code lua/ping.lua} (cjson), the other two by {@code TrackingPublisher}.
     */
    public record TrackingMessage(String type, UUID orderId, UUID riderId, Double lat, Double lng, Double heading,
                                  Double speedMps, Long ts, OrderStatus status, OrderStatus from) {

        public static final String LOCATION = "location";
        public static final String STATUS = "status";
        public static final String ASSIGNED = "assigned";

        public static TrackingMessage status(UUID orderId, OrderStatus from, OrderStatus to) {
            return new TrackingMessage(STATUS, orderId, null, null, null, null, null, null, to, from);
        }

        public static TrackingMessage assigned(UUID orderId, UUID riderId) {
            return new TrackingMessage(ASSIGNED, orderId, riderId, null, null, null, null, null, null, null);
        }
    }

    public record Point(double lat, double lng) {
    }

    /** The rider's last known position; {@code ts} (epoch ms) is null for a rider that never pinged. */
    public record RiderLocation(double lat, double lng, Double heading, Long ts) {
    }

    /** SSE {@code snapshot}: sent once, first, on every (re)connect. Full state; later events are deltas. */
    public record SnapshotEvent(UUID orderId, OrderStatus status, UUID riderId, RiderLocation rider,
                                Long etaSeconds, String etaPhase, Instant promisedAt, Point pickup, Point dropoff) {
    }

    /** SSE {@code location}. */
    public record LocationEvent(UUID orderId, UUID riderId, double lat, double lng, Double heading, Long ts) {
    }

    /** SSE {@code eta}: {@code phase} is TO_PICKUP or TO_DROPOFF ({@code EtaCalculator.Phase}). */
    public record EtaEvent(UUID orderId, long etaSeconds, String phase) {
    }

    /** SSE {@code status}. */
    public record StatusEvent(UUID orderId, OrderStatus from, OrderStatus status) {
    }

    /** SSE {@code assigned}. */
    public record AssignedEvent(UUID orderId, UUID riderId) {
    }
}

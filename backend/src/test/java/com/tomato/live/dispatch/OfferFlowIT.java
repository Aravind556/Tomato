package com.tomato.live.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.common.redis.StreamReadConnections;
import com.tomato.live.common.security.Role;
import com.tomato.live.dispatch.repository.DispatchQueue;
import com.tomato.live.dispatch.repository.OfferRepository;
import com.tomato.live.dispatch.service.DispatchMaintenance;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Step 5 dispatch through the real HTTP API with the workers running: READY → offer, the offer routes, accept /
 * decline / expiry / late accept, release on DELIVERED / CANCELLED, D19(b) ranking, retries and the reconciler.
 */
class OfferFlowIT extends DispatchITBase {

    @Autowired
    private DispatchQueue queue;

    @Autowired
    private OfferRepository offerRepository;

    @Autowired
    private TransactionTemplate transactions;

    @Autowired
    private StreamReadConnections streamReadConnections;

    @Autowired
    private LettuceConnectionFactory sharedConnections;

    // ---------------------------------------------------------------- offer

    @Test
    void readyOrderIsOfferedToTheNearestPingedRiderWithinTwoSeconds() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID near = pingedRider(2, city, 500);
        UUID far = pingedRider(2, city, 2_000);

        UUID order = readyOrder(shop);
        JsonNode offer = Awaitility.await().atMost(Duration.ofSeconds(2)).pollInterval(Duration.ofMillis(25))
                .until(() -> offers(near).stream().filter(o -> o.get("order_id").asString().equals(order.toString()))
                        .findFirst().orElse(null), o -> o != null);

        assertThat(names(offer)).containsExactlyInAnyOrder("offer_id", "order_id", "expires_at", "pickup", "dropoff",
                "distance_m", "batched", "batch_with");
        assertThat(names(offer.get("pickup"))).containsExactlyInAnyOrder("lat", "lng");
        assertThat(names(offer.get("dropoff"))).containsExactlyInAnyOrder("lat", "lng");
        assertThat(offer.get("pickup").get("lat").asDouble()).isCloseTo(city.lat(), org.assertj.core.data.Offset.offset(1e-6));
        assertThat(offer.get("distance_m").asInt()).isBetween(450, 550);
        assertThat(offer.get("batched").asBoolean()).isFalse();
        Instant expiresAt = Instant.parse(offer.get("expires_at").asString());
        assertThat(expiresAt).isBetween(Instant.now().plusSeconds(20), Instant.now().plusSeconds(40));

        assertThat(offers(far)).isEmpty();
        assertThat(pendingOffers(near)).isEqualTo(1);
        assertThat(pendingOffers(far)).isZero();

        assertThat(eventTypes(order)).containsSubsequence("STATUS_CHANGED", "DISPATCH_STARTED", "OFFER_CREATED");
        JsonNode created = payloads(order, "OFFER_CREATED").getFirst();
        assertThat(created.get("rider_id").asString()).isEqualTo(near.toString());
        assertThat(created.get("offer_id").asString()).isEqualTo(offer.get("offer_id").asString());
        assertThat(created.get("attempt").asInt()).isEqualTo(1);
        assertThat(created.get("distance_m").asInt()).isBetween(450, 550);
        assertThat(created.get("batched").asBoolean()).isFalse();
        assertThat(created.get("rider_pinged").asBoolean()).isTrue();
        // the INSERT returns expires_at (no second read): the event and the offer agree to the millisecond
        assertThat(Instant.parse(created.get("expires_at").asString())).isEqualTo(expiresAt);

        JsonNode view = get("/api/orders/" + order, shop.customerToken()).body();
        assertThat(view.get("dispatch").get("state").asString()).isEqualTo("OFFERED");
        assertThat(view.get("dispatch").get("attempt").asInt()).isEqualTo(1);
    }

    @Test
    void duplicateJobsForAnOfferedOrderAreHarmless() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(2, city, 300);
        UUID order = readyOrder(shop);
        awaitOfferId(rider, order);

        for (int i = 0; i < 10; i++) {
            queue.enqueue(order, DispatchQueue.Trigger.RECONCILE);
        }
        // handled = acknowledged AND deleted (one script after handling): wait until none of THIS order's 10 jobs
        // is left in the stream, rather than on the global jobs_handled counter
        Awaitility.await().atMost(OFFER_WAIT).pollInterval(Duration.ofMillis(50))
                .until(() -> streamEntriesFor(order) == 0);

        assertThat(payloads(order, "OFFER_CREATED")).hasSize(1);
        assertThat(pendingOffers(rider)).isEqualTo(1);
        assertThat(dispatchAttempt(order)).isEqualTo(1);
    }

    // ---------------------------------------------------------------- accept

    @Test
    void acceptAssignsTheOrderAndReAcceptIsIdempotent() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(2, city, 400);
        UUID order = readyOrder(shop);
        UUID offer = awaitOfferId(rider, order);

        ApiResponse res = accept(rider, offer);
        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        assertThat(res.headers().getFirst("Idempotent-Replayed")).isNull();
        JsonNode body = res.body();
        assertThat(names(body)).containsExactlyInAnyOrder("offer_id", "order_id", "rider_id", "status",
                "order_status", "assigned_at", "accepted_at", "pickup", "dropoff", "distance_m", "batched", "batch_with");
        assertThat(body.get("offer_id").asString()).isEqualTo(offer.toString());
        assertThat(body.get("order_id").asString()).isEqualTo(order.toString());
        assertThat(body.get("rider_id").asString()).isEqualTo(rider.toString());
        assertThat(body.get("status").asString()).isEqualTo("ACCEPTED");
        assertThat(body.get("order_status").asString()).isEqualTo("READY");

        assertThat(orderRider(order)).isEqualTo(rider);
        assertThat(activeLoad(rider)).isEqualTo(1);
        assertThat(pendingOffers(rider)).isZero();
        assertThat(eventTypes(order)).containsSubsequence("OFFER_CREATED", "OFFER_ACCEPTED", "RIDER_ASSIGNED");
        assertThat(redis.opsForSet().isMember(RedisKeys.riderOrders(rider), order.toString())).isTrue();
        assertThat(offers(rider)).isEmpty();
        JsonNode view = get("/api/orders/" + order, shop.customerToken()).body();
        assertThat(view.get("dispatch").get("state").asString()).isEqualTo("ASSIGNED");
        assertThat(view.get("rider_id").asString()).isEqualTo(rider.toString());

        ApiResponse again = accept(rider, offer);
        assertThat(again.status()).as(again.raw()).isEqualTo(200);
        assertThat(again.headers().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(again.body().get("offer_id").asString()).isEqualTo(offer.toString());
        assertThat(eventCount(order, "OFFER_ACCEPTED")).isEqualTo(1);
        assertThat(activeLoad(rider)).isEqualTo(1);
        assertDispatchInvariants(List.of(rider));
    }

    @Test
    void offerRoutesAreRiderSelfOnlyAndOtherRidersOffersAreNotFound() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(2, city, 400);
        UUID other = insertRider(2);
        UUID order = readyOrder(shop);
        UUID offer = awaitOfferId(rider, order);
        String path = "/api/riders/" + rider + "/offers";

        assertErrorEnvelope(get(path, null), 401, "UNAUTHENTICATED");
        assertErrorEnvelope(get(path, riderToken(other)), 403, "FORBIDDEN");
        assertErrorEnvelope(get(path, shop.customerToken()), 403, "FORBIDDEN");
        assertErrorEnvelope(get(path, adminToken()), 403, "FORBIDDEN");
        assertErrorEnvelope(post(path + "/" + offer + "/accept", riderToken(other), null), 403, "FORBIDDEN");
        assertErrorEnvelope(post(path + "/" + offer + "/decline", shop.restaurantToken(), null), 403, "FORBIDDEN");

        // the other rider, on its own path, cannot reach (or learn about) this rider's offer
        assertErrorEnvelope(accept(other, offer), 404, "NOT_FOUND");
        assertErrorEnvelope(decline(other, offer), 404, "NOT_FOUND");
        assertErrorEnvelope(accept(rider, UUID.randomUUID()), 404, "NOT_FOUND");

        assertThat(offerStatus(offer)).isEqualTo("PENDING");
        assertThat(orderRider(order)).isNull();
    }

    // ---------------------------------------------------------------- decline

    @Test
    void declineOffersTheNextRiderAndTheDecliningRiderIsInCooldown() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID near = pingedRider(2, city, 300);
        UUID far = pingedRider(2, city, 1_500);
        UUID order = readyOrder(shop);
        UUID first = awaitOfferId(near, order);

        ApiResponse res = decline(near, first);
        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        assertThat(names(res.body())).containsExactlyInAnyOrder("offer_id", "order_id", "status");
        assertThat(res.body().get("status").asString()).isEqualTo("DECLINED");
        ApiResponse again = decline(near, first);
        assertThat(again.status()).isEqualTo(200);
        assertThat(again.body().get("status").asString()).isEqualTo("DECLINED");
        assertThat(pendingOffers(near)).isZero();
        assertThat(eventCount(order, "OFFER_DECLINED")).isEqualTo(1);
        assertErrorEnvelope(accept(near, first), 409, "OFFER_NOT_PENDING");

        UUID second = awaitOfferId(far, order);
        assertThat(second).isNotEqualTo(first);
        assertThat(payloads(order, "OFFER_CREATED").get(1).get("attempt").asInt()).isEqualTo(2);

        // both declined: nobody eligible (cooldown), the order waits with ALL_RIDERS_FULL
        assertThat(decline(far, second).status()).isEqualTo(200);
        Awaitility.await().atMost(OFFER_WAIT).until(() -> !payloads(order, "DISPATCH_RETRY_SCHEDULED").isEmpty());
        assertThat(payloads(order, "DISPATCH_RETRY_SCHEDULED").getFirst().get("reason").asString())
                .isEqualTo("ALL_RIDERS_FULL");
        assertThat(offerCount(order, near)).isEqualTo(1);
        assertThat(offerCount(order, far)).isEqualTo(1);
        assertDispatchInvariants(List.of(near, far));
    }

    @Test
    void theTimelineHidesOffersMadeToOtherRidersFromNonAdmins() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID near = pingedRider(2, city, 300);
        UUID far = pingedRider(2, city, 1_500);
        UUID order = readyOrder(shop);
        assertThat(decline(near, awaitOfferId(near, order)).status()).isEqualTo(200);
        assertThat(accept(far, awaitOfferId(far, order)).status()).isEqualTo(200);

        for (String token : List.of(shop.customerToken(), shop.restaurantToken(), riderToken(far))) {
            JsonNode timeline = get("/api/orders/" + order, token).body().get("timeline");
            assertThat(timeline.toString()).doesNotContain(near.toString());
            assertThat(timeline.toString()).contains("OFFER_ACCEPTED").contains(far.toString());
        }
        JsonNode adminTimeline = get("/api/orders/" + order, adminToken()).body().get("timeline");
        assertThat(adminTimeline.toString()).contains(near.toString()).contains("OFFER_DECLINED");
        assertErrorEnvelope(get("/api/orders/" + order, riderToken(near)), 403, "FORBIDDEN");
    }

    // ---------------------------------------------------------------- expiry

    @Test
    void expiredOfferIsSweptReleasedAndOfferedToTheNextRider() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID near = pingedRider(2, city, 300);
        UUID far = pingedRider(2, city, 1_500);
        UUID order = readyOrder(shop);
        UUID first = awaitOfferId(near, order);

        expireNow(first);
        Awaitility.await().atMost(OFFER_WAIT).until(() -> offerStatus(first).equals("EXPIRED"));
        assertThat(pendingOffers(near)).isZero();
        JsonNode expired = payloads(order, "OFFER_EXPIRED").getFirst();
        assertThat(expired.get("offer_id").asString()).isEqualTo(first.toString());
        assertThat(expired.get("rider_id").asString()).isEqualTo(near.toString());
        assertThat(expired.get("expired_at").asString()).isNotBlank();

        UUID second = awaitOfferId(far, order);
        assertThat(second).isNotEqualTo(first);
        assertThat(offerCount(order, near)).as("the rider that let it expire is in cooldown").isEqualTo(1);

        // accepting the expired offer: 409 and the attempt is logged
        assertErrorEnvelope(accept(near, first), 409, "OFFER_EXPIRED");
        assertThat(eventCount(order, "OFFER_LATE_ACCEPT_REJECTED")).isEqualTo(1);
        assertThat(orderRider(order)).isNull();
        assertDispatchInvariants(List.of(near, far));
    }

    @Test
    void acceptAfterExpiresAtIsRejectedEvenBeforeTheSweeperRuns() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(1, city, 300);
        UUID order = readyOrder(shop);
        UUID offer = awaitOfferId(rider, order);

        expireNow(offer);
        ApiResponse res = accept(rider, offer);
        assertErrorEnvelope(res, 409, "OFFER_EXPIRED");
        assertThat(res.error().get("details").get("offer_id").asString()).isEqualTo(offer.toString());
        JsonNode late = payloads(order, "OFFER_LATE_ACCEPT_REJECTED").getFirst();
        assertThat(late.get("offer_id").asString()).isEqualTo(offer.toString());
        assertThat(late.get("rider_id").asString()).isEqualTo(rider.toString());
        assertThat(late.get("late_by_ms").asLong()).isGreaterThanOrEqualTo(0);
        assertThat(late.get("expires_at").asString()).isNotBlank();

        assertThat(orderRider(order)).isNull();
        assertThat(activeLoad(rider)).isZero();
        Awaitility.await().atMost(OFFER_WAIT).until(() -> offerStatus(offer).equals("EXPIRED"));
        assertThat(pendingOffers(rider)).isZero();
        assertDispatchInvariants(List.of(rider));
    }

    // ---------------------------------------------------------------- release

    @Test
    void deliveredReleasesTheRidersSlot() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(2, city, 300);
        UUID order = readyOrder(shop);
        UUID offer = awaitOfferId(rider, order);
        assertThat(accept(rider, offer).status()).isEqualTo(200);

        assertThat(setStatus(order, riderToken(rider), "PICKED_UP").status()).isEqualTo(200);
        assertThat(activeLoad(rider)).isEqualTo(1);
        assertThat(setStatus(order, riderToken(rider), "DELIVERED").status()).isEqualTo(200);

        assertThat(activeLoad(rider)).isZero();
        assertThat(pendingOffers(rider)).isZero();
        JsonNode released = payloads(order, "RIDER_RELEASED").getFirst();
        assertThat(released.get("rider_id").asString()).isEqualTo(rider.toString());
        assertThat(released.get("offer_id").asString()).isEqualTo(offer.toString());
        assertThat(released.get("reason").asString()).isEqualTo("DELIVERED");
        Awaitility.await().atMost(Duration.ofSeconds(2))
                .until(() -> !redis.opsForSet().isMember(RedisKeys.riderOrders(rider), order.toString()));
        assertDispatchInvariants(List.of(rider));
    }

    @Test
    void cancellingAnOfferedOrderCancelsTheOfferAndFreesTheReservation() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(1, city, 300);
        UUID order = readyOrder(shop);
        UUID offer = awaitOfferId(rider, order);

        assertThat(setStatus(order, adminToken(), "CANCELLED", "kitchen closed").status()).isEqualTo(200);

        assertThat(offerStatus(offer)).isEqualTo("CANCELLED");
        assertThat(pendingOffers(rider)).isZero();
        JsonNode cancelled = payloads(order, "OFFER_CANCELLED").getFirst();
        assertThat(cancelled.get("offer_id").asString()).isEqualTo(offer.toString());
        assertThat(cancelled.get("rider_id").asString()).isEqualTo(rider.toString());
        assertThat(offers(rider)).isEmpty();
        assertErrorEnvelope(accept(rider, offer), 409, "ORDER_NOT_AVAILABLE");
        assertThat(eventCount(order, "RIDER_RELEASED")).isZero();
        assertDispatchInvariants(List.of(rider));
    }

    @Test
    void cancellingAnAssignedOrderReleasesTheRider() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(1, city, 300);
        UUID order = readyOrder(shop);
        UUID offer = awaitOfferId(rider, order);
        assertThat(accept(rider, offer).status()).isEqualTo(200);

        assertThat(setStatus(order, adminToken(), "CANCELLED", "customer unreachable").status()).isEqualTo(200);

        assertThat(activeLoad(rider)).isZero();
        assertThat(payloads(order, "RIDER_RELEASED").getFirst().get("reason").asString()).isEqualTo("CANCELLED");
        assertErrorEnvelope(accept(rider, offer), 409, "ORDER_NOT_AVAILABLE");
        Awaitility.await().atMost(Duration.ofSeconds(2))
                .until(() -> !redis.opsForSet().isMember(RedisKeys.riderOrders(rider), order.toString()));
        assertDispatchInvariants(List.of(rider));
    }

    // ---------------------------------------------------------------- D19(b)

    @Test
    void aPingedRiderIsPreferredOverANearerNeverPingedRider() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID unpinged = unpingedRider(2, city, 200);
        UUID pinged = pingedRider(2, city, 4_000);
        UUID order = readyOrder(shop);

        awaitOfferId(pinged, order);
        assertThat(offers(unpinged)).isEmpty();
        JsonNode created = payloads(order, "OFFER_CREATED").getFirst();
        assertThat(created.get("rider_id").asString()).isEqualTo(pinged.toString());
        assertThat(created.get("rider_pinged").asBoolean()).isTrue();
    }

    /**
     * D19(b) past the fallback moment: the order has been READY for 30 s (longer than unpinged-fallback-after, 15 s),
     * so a never-pinged rider WOULD be eligible as a fallback; a pinged rider with capacity is still preferred, even
     * though the never-pinged one is much nearer. (The test above only covers the first 15 s.)
     */
    @Test
    void aPingedRiderIsStillPreferredAfterTheFallbackMoment() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID unpinged = unpingedRider(2, city, 200);
        UUID pinged = pingedRider(2, city, 4_000);
        UUID order = placedPaidAccepted(shop);
        // READY for 30 s already (SQL: no READY job yet), then one job
        jdbc.sql("""
                        UPDATE orders SET status = 'READY', ready_at = now() - interval '30 seconds', updated_at = now()
                         WHERE id = :id""")
                .param("id", order).update();
        queue.enqueue(order, DispatchQueue.Trigger.READY);

        awaitOfferId(pinged, order);
        assertThat(offers(unpinged)).isEmpty();
        JsonNode created = payloads(order, "OFFER_CREATED").getFirst();
        assertThat(created.get("rider_id").asString()).isEqualTo(pinged.toString());
        assertThat(created.get("rider_pinged").asBoolean()).isTrue();
        assertThat(payloads(order, "OFFER_CREATED")).hasSize(1);
    }

    @Test
    void neverPingedRidersAreOnlyAFallbackAfterTheOrderWaitedLongEnough() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID unpinged = unpingedRider(2, city, 200);
        long fallbacksBefore = dispatchMetrics.snapshot().unpingedFallbacks();
        UUID order = readyOrder(shop);

        Awaitility.await().atMost(OFFER_WAIT).until(() -> !payloads(order, "DISPATCH_RETRY_SCHEDULED").isEmpty());
        JsonNode retry = payloads(order, "DISPATCH_RETRY_SCHEDULED").getFirst();
        assertThat(retry.get("reason").asString()).isEqualTo("UNPINGED_RIDERS_ONLY");
        assertThat(retry.get("retry_in_s").asInt()).isBetween(1, 5);
        assertThat(offers(unpinged)).isEmpty();
        assertThat(pendingOffers(unpinged)).isZero();

        // pretend the order has been READY for longer than unpinged-fallback-after (15 s)
        jdbc.sql("UPDATE orders SET ready_at = ready_at - interval '30 seconds' WHERE id = :id").param("id", order)
                .update();
        UUID offer = UUID.fromString(Awaitility.await().atMost(Duration.ofSeconds(10))
                .pollInterval(Duration.ofMillis(100))
                .until(() -> offers(unpinged), l -> !l.isEmpty()).getFirst().get("offer_id").asString());
        JsonNode created = payloads(order, "OFFER_CREATED").getFirst();
        assertThat(created.get("offer_id").asString()).isEqualTo(offer.toString());
        assertThat(created.get("rider_pinged").asBoolean()).isFalse();
        assertThat(dispatchMetrics.snapshot().unpingedFallbacks()).isGreaterThan(fallbacksBefore);
    }

    // ---------------------------------------------------------------- retries and reconciler

    @Test
    void noRiderSchedulesARetryWhoseEventIsThrottled() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID order = readyOrder(shop);

        Awaitility.await().atMost(OFFER_WAIT).until(() -> !payloads(order, "DISPATCH_RETRY_SCHEDULED").isEmpty());
        JsonNode retry = payloads(order, "DISPATCH_RETRY_SCHEDULED").getFirst();
        assertThat(names(retry)).containsExactlyInAnyOrder("attempt", "reason", "next_radius_km", "retry_in_s");
        assertThat(retry.get("attempt").asInt()).isEqualTo(1);
        assertThat(retry.get("reason").asString()).isEqualTo("NO_RIDER_IN_RADIUS");
        assertThat(retry.get("next_radius_km").asDouble()).isEqualTo(8.0);
        assertThat(retry.get("retry_in_s").asInt()).isEqualTo(5);
        assertThat(eventTypes(order)).containsSubsequence("DISPATCH_STARTED", "DISPATCH_RETRY_SCHEDULED");
        assertThat(get("/api/orders/" + order, shop.customerToken()).body().get("dispatch").get("state").asString())
                .isEqualTo("SEARCHING");

        // the next round runs ~5 s later: attempt grows, but the same-reason event is not repeated
        Awaitility.await().atMost(Duration.ofSeconds(9)).pollInterval(Duration.ofMillis(200))
                .until(() -> dispatchAttempt(order) >= 2);
        assertThat(payloads(order, "DISPATCH_RETRY_SCHEDULED")).hasSize(1);

        // a rider shows up: the next retry offers the order
        UUID rider = pingedRider(2, city, 700);
        awaitOfferIdWithin(rider, order, Duration.ofSeconds(9));
    }

    @Test
    void ridersInRangeButFullGiveAllRidersFull() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(1, city, 300);
        jdbc.sql("UPDATE riders SET active_load = 1 WHERE id = :id").param("id", rider).update();
        try {
            UUID order = readyOrder(shop);
            Awaitility.await().atMost(OFFER_WAIT)
                    .until(() -> !payloads(order, "DISPATCH_RETRY_SCHEDULED").isEmpty());
            assertThat(payloads(order, "DISPATCH_RETRY_SCHEDULED").getFirst().get("reason").asString())
                    .isEqualTo("ALL_RIDERS_FULL");
            assertThat(offerCount(order, rider)).isZero();
        } finally {
            jdbc.sql("UPDATE riders SET active_load = 0 WHERE id = :id").param("id", rider).update();
        }
    }

    @Test
    void theReconcilerReEnqueuesAReadyOrderWhoseJobWasLost() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(2, city, 300);
        UUID order = placedPaidAccepted(shop);
        long before = dispatchMetrics.snapshot().reconciledJobs();

        // READY in Postgres without the job (as if the after-commit XADD had been lost), last activity 20 s ago
        jdbc.sql("""
                        UPDATE orders SET status = 'READY', ready_at = now() - interval '20 seconds',
                                          updated_at = now() - interval '20 seconds'
                         WHERE id = :id""")
                .param("id", order).update();

        awaitOfferIdWithin(rider, order, Duration.ofSeconds(12));
        assertThat(dispatchMetrics.snapshot().reconciledJobs()).isGreaterThan(before);
        assertThat(payloads(order, "OFFER_CREATED")).hasSize(1);
    }

    // ---------------------------------------------------------------- admin

    @Test
    void adminMetricsHaveADispatchSection() {
        JsonNode metrics = get("/api/admin/metrics", adminToken()).body();
        assertThat(names(metrics.get("dispatch"))).containsExactlyInAnyOrder("queue_length", "pending_entries",
                "delayed", "queue_sampled_at", "jobs_handled", "jobs_obsolete", "job_failures", "jobs_claimed",
                "offers_made", "offers_accepted", "offers_declined", "offers_expired", "offers_cancelled",
                "late_accepts_rejected", "unpinged_fallback_offers", "retries_scheduled", "retries_moved",
                "reconciled_jobs", "jobs_dead_lettered", "rider_orders_repaired");
        Awaitility.await().atMost(OFFER_WAIT)
                .until(() -> !get("/api/admin/metrics", adminToken()).body().get("dispatch").get("queue_length")
                        .isNull());
        assertErrorEnvelope(get("/api/admin/metrics", tokenFor(UUID.randomUUID(), Role.RIDER)), 403, "FORBIDDEN");
    }

    // ---------------------------------------------------------------- QA additions (step 5)

    /**
     * An offer past {@code expires_at} that the sweeper has not settled yet (the sweeper is parked on the rider's row,
     * held by the test) is still PENDING in the table, but it is no longer offered: GET /offers leaves it out (DB
     * clock) and the order shows SEARCHING, not OFFERED.
     */
    @Test
    void anExpiredOfferIsHiddenBeforeTheSweeperSettlesIt() throws Exception {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(1, city, 300);
        UUID order = readyOrder(shop);
        UUID offer = awaitOfferId(rider, order);
        try (Connection lock = lockConnection()) {
            lockRiderRows(lock, rider);
            expireNow(offer);
            awaitBlocked(SWEEPER_RIDER_LOCK_SQL, 1); // the sweeper has the offer row, waits for the rider row

            assertThat(offerStatus(offer)).as("not settled yet").isEqualTo("PENDING");
            assertThat(offers(rider)).isEmpty();
            JsonNode view = get("/api/orders/" + order, shop.customerToken()).body();
            assertThat(view.get("dispatch").get("state").asString()).isEqualTo("SEARCHING");
            lock.rollback();
        }
        Awaitility.await().atMost(OFFER_WAIT).until(() -> offerStatus(offer).equals("EXPIRED"));
        assertThat(pendingOffers(rider)).isZero();
        assertDispatchInvariants(List.of(rider));
    }

    /**
     * The accept guards after the offer UPDATE roll the whole accept back. RIDER_AT_CAPACITY: the rider holds no
     * reserved slot for the offer (counter drift, built with SQL): 409, the offer stays PENDING, nothing assigned.
     */
    @Test
    void acceptWithoutAReservedSlotIsRefusedAndRolledBack() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = insertRider(1); // pending_offers = 0: no reservation behind the offer
        UUID order = insertOrder(shop.customer(), shop.restaurant(), null, "READY", "k-" + UUID.randomUUID());
        track(order);
        UUID offer = insertOffer(order, rider, "PENDING");

        ApiResponse res = accept(rider, offer);

        assertErrorEnvelope(res, 409, "RIDER_AT_CAPACITY");
        assertThat(offerStatus(offer)).as("offer UPDATE rolled back").isEqualTo("PENDING");
        assertThat(orderRider(order)).isNull();
        assertThat(activeLoad(rider)).isZero();
        assertThat(pendingOffers(rider)).isZero();
        assertThat(eventCount(order, "OFFER_ACCEPTED")).isZero();
        assertThat(eventCount(order, "RIDER_ASSIGNED")).isZero();
    }

    /**
     * ORDER_NOT_AVAILABLE ("taken"): the order already has another rider (impossible through the API, built with SQL
     * to reach the last guard, {@code UPDATE orders … WHERE rider_id IS NULL}): 409 and the offer UPDATE and the
     * reservation move are rolled back.
     */
    @Test
    void acceptOfAnOrderThatAlreadyHasARiderIsRefusedAndRolledBack() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID holder = insertRider(1);
        UUID rider = insertRider(1);
        jdbc.sql("UPDATE riders SET pending_offers = 1 WHERE id = :id").param("id", rider).update();
        UUID order = insertOrder(shop.customer(), shop.restaurant(), holder, "READY", "k-" + UUID.randomUUID());
        UUID offer = insertOffer(order, rider, "PENDING");
        try {
            ApiResponse res = accept(rider, offer);

            assertErrorEnvelope(res, 409, "ORDER_NOT_AVAILABLE");
            assertThat(offerStatus(offer)).as("offer UPDATE rolled back").isEqualTo("PENDING");
            assertThat(orderRider(order)).isEqualTo(holder);
            assertThat(pendingOffers(rider)).as("reservation move rolled back").isEqualTo(1);
            assertThat(activeLoad(rider)).isZero();
            assertThat(eventCount(order, "OFFER_ACCEPTED")).isZero();
        } finally {
            // never leave a PENDING offer on an assigned order behind (it breaks every later invariant check)
            jdbc.sql("UPDATE offers SET status = 'CANCELLED' WHERE id = :id").param("id", offer).update();
            jdbc.sql("UPDATE riders SET pending_offers = 0 WHERE id = :id").param("id", rider).update();
            jdbc.sql("UPDATE orders SET status = 'CANCELLED' WHERE id = :id").param("id", order).update();
        }
    }

    /** Decline answers precisely for every non-PENDING offer, and bad path ids are 400 in the envelope. */
    @Test
    void declineOfASettledOfferIsAConflictAndBadIdsAreValidationErrors() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(2, city, 300);

        UUID accepted = readyOrder(shop);
        UUID offer1 = awaitOfferId(rider, accepted);
        assertThat(accept(rider, offer1).status()).isEqualTo(200);
        ApiResponse res = decline(rider, offer1);
        assertErrorEnvelope(res, 409, "OFFER_NOT_PENDING");
        assertThat(res.error().get("details").get("offer_status").asString()).isEqualTo("ACCEPTED");
        assertThat(orderRider(accepted)).isEqualTo(rider);

        UUID lapsed = readyOrder(shop);
        UUID offer2 = awaitOfferId(rider, lapsed);
        expireNow(offer2);
        Awaitility.await().atMost(OFFER_WAIT).until(() -> offerStatus(offer2).equals("EXPIRED"));
        assertErrorEnvelope(decline(rider, offer2), 409, "OFFER_EXPIRED");
        assertErrorEnvelope(accept(rider, offer2), 409, "OFFER_EXPIRED");

        UUID cancelled = readyOrder(shop);
        UUID offer3 = awaitOfferId(rider, cancelled);
        assertThat(setStatus(cancelled, adminToken(), "CANCELLED", "closed").status()).isEqualTo(200);
        res = decline(rider, offer3);
        assertErrorEnvelope(res, 409, "OFFER_NOT_PENDING");
        assertThat(res.error().get("details").get("offer_status").asString()).isEqualTo("CANCELLED");

        assertThat(eventCount(accepted, "OFFER_DECLINED") + eventCount(lapsed, "OFFER_DECLINED")
                + eventCount(cancelled, "OFFER_DECLINED")).isZero();
        assertThat(activeLoad(rider)).isEqualTo(1);
        assertThat(pendingOffers(rider)).isZero();
        assertDispatchInvariants(List.of(rider));

        String token = riderToken(rider);
        assertErrorEnvelope(get("/api/riders/not-a-uuid/offers", token), 400, "VALIDATION_FAILED");
        assertErrorEnvelope(post("/api/riders/" + rider + "/offers/not-a-uuid/accept", token, null), 400,
                "VALIDATION_FAILED");
        assertErrorEnvelope(post("/api/riders/" + rider + "/offers/not-a-uuid/decline", token, null), 400,
                "VALIDATION_FAILED");
        assertErrorEnvelope(decline(rider, UUID.randomUUID()), 404, "NOT_FOUND");
    }

    /** After a real accept only that rider (or admin) moves the order on; then the slot is free again. */
    @Test
    void onlyTheAssignedRiderMayPickUpAndDeliver() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(1, city, 300);
        UUID other = pingedRider(1, city, 5_000);
        UUID order = readyOrder(shop);
        UUID offer = awaitOfferId(rider, order);
        assertThat(accept(rider, offer).status()).isEqualTo(200);

        assertErrorEnvelope(setStatus(order, riderToken(other), "PICKED_UP"), 403, "FORBIDDEN");
        assertErrorEnvelope(setStatus(order, shop.restaurantToken(), "PICKED_UP"), 403, "FORBIDDEN");
        assertErrorEnvelope(setStatus(order, riderToken(rider), "DELIVERED"), 409, "ILLEGAL_TRANSITION");
        ApiResponse picked = setStatus(order, riderToken(rider), "PICKED_UP");
        assertThat(picked.status()).as(picked.raw()).isEqualTo(200);
        JsonNode dispatch = picked.body().get("dispatch");
        assertThat(dispatch == null || dispatch.isNull()).as("no dispatch sub-state after pick-up").isTrue();
        assertErrorEnvelope(setStatus(order, riderToken(other), "DELIVERED"), 403, "FORBIDDEN");
        assertErrorEnvelope(setStatus(order, adminToken(), "CANCELLED", "too late"), 409, "ILLEGAL_TRANSITION");
        assertThat(setStatus(order, riderToken(rider), "DELIVERED").status()).isEqualTo(200);

        // idempotent re-accept after delivery: same assignment, current order status
        ApiResponse again = accept(rider, offer);
        assertThat(again.status()).as(again.raw()).isEqualTo(200);
        assertThat(again.headers().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(again.body().get("order_status").asString()).isEqualTo("DELIVERED");
        assertThat(eventCount(order, "OFFER_ACCEPTED")).isEqualTo(1);
        assertThat(eventCount(order, "RIDER_RELEASED")).isEqualTo(1);
        assertThat(activeLoad(rider)).isZero();
        assertThat(activeLoad(other)).isZero();
        assertDispatchInvariants(List.of(rider, other));
    }

    /** A job for an unknown order and one for a cancelled order are acknowledged (and deleted) as obsolete. */
    @Test
    void jobsForUnknownOrCancelledOrdersAreAcknowledgedAsObsolete() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID cancelled = placedPaidAccepted(shop);
        assertThat(setStatus(cancelled, shop.restaurantToken(), "CANCELLED", "closed").status()).isEqualTo(200);
        List<String> eventsBefore = eventTypes(cancelled);
        UUID unknown = UUID.randomUUID();
        long obsoleteBefore = dispatchMetrics.snapshot().jobsObsolete();

        queue.enqueue(unknown, DispatchQueue.Trigger.RECONCILE);
        queue.enqueue(cancelled, DispatchQueue.Trigger.RECONCILE);

        Awaitility.await().atMost(OFFER_WAIT)
                .until(() -> dispatchMetrics.snapshot().jobsObsolete() >= obsoleteBefore + 2
                        && streamEntriesFor(unknown) == 0 && streamEntriesFor(cancelled) == 0);
        assertThat(eventTypes(cancelled)).isEqualTo(eventsBefore);
        assertThat(dispatchAttempt(cancelled)).isZero();
    }

    /**
     * XAUTOCLAIM: a job delivered to a consumer that died before acknowledging it (built in Redis: read by a
     * "dead" consumer of the group, idle time pushed past claim-min-idle) is claimed by the claimer consumer within
     * one claim interval (5 s) and handled: the order gets its offer, and the dead consumer has nothing pending.
     * The order's last activity is fresh, so the reconciler (10 s) cannot be what rescued it.
     */
    @Test
    void aJobLeftPendingByADeadConsumerIsClaimedAndHandled() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(2, city, 300);
        UUID order = placedPaidAccepted(shop);
        // READY without the after-commit job (that job is the one the dead consumer will hold)
        jdbc.sql("UPDATE orders SET status = 'READY', ready_at = now(), updated_at = now() WHERE id = :id")
                .param("id", order).update();
        String dead = "dead-consumer-" + UUID.randomUUID();
        long claimedBefore = dispatchMetrics.snapshot().jobsClaimed();

        String entryId = redis.execute(new DefaultRedisScript<>("""
                        local id = redis.call('XADD', KEYS[1], '*', 'order_id', ARGV[2], 'reason', 'RECONCILE')
                        local res = redis.call('XREADGROUP', 'GROUP', ARGV[1], ARGV[3], 'COUNT', 1000,
                                               'STREAMS', KEYS[1], '>')
                        local args = {'XCLAIM', KEYS[1], ARGV[1], ARGV[3], '0'}
                        local n = 0
                        if res then
                          for _, e in ipairs(res[1][2]) do args[#args + 1] = e[1]; n = n + 1 end
                        end
                        if n > 0 then
                          args[#args + 1] = 'IDLE'
                          args[#args + 1] = '120000'
                          redis.call(unpack(args))
                        end
                        return id
                        """, String.class), List.of(RedisKeys.DISPATCH_JOBS), RedisKeys.DISPATCH_GROUP,
                order.toString(), dead);
        assertThat(entryId).isNotBlank();
        assertThat(deadPending(dead)).as("the job is pending at the dead consumer").isPositive();

        awaitOfferIdWithin(rider, order, Duration.ofSeconds(9));
        assertThat(dispatchMetrics.snapshot().jobsClaimed()).isGreaterThan(claimedBefore);
        Awaitility.await().atMost(Duration.ofSeconds(2)).until(() -> deadPending(dead) == 0);
        assertThat(streamEntriesFor(order)).as("acknowledged and deleted").isZero();
        assertThat(payloads(order, "OFFER_CREATED")).hasSize(1);
    }

    /**
     * The reconciler skips an order whose retry is already waiting in {@code dispatch:delayed} (no double round), and
     * re-enqueues it once that retry is gone.
     */
    @Test
    void theReconcilerDoesNotReEnqueueAnOrderWhoseRetryIsWaiting() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID order = readyOrder(shop);
        Awaitility.await().atMost(OFFER_WAIT).until(() -> !payloads(order, "DISPATCH_RETRY_SCHEDULED").isEmpty());
        try {
            // the retry waits far in the future, and the order looks stale to the reconciler
            redis.opsForZSet().add(RedisKeys.DISPATCH_DELAYED, order.toString(), redisNowMs() + 600_000);
            jdbc.sql("UPDATE orders SET updated_at = now() - interval '20 seconds' WHERE id = :id")
                    .param("id", order).update();
            int attempt = dispatchAttempt(order);

            maintenance.reconcileOnce();
            maintenance.reconcileOnce();
            Awaitility.await().during(Duration.ofMillis(1_500)).atMost(Duration.ofSeconds(3))
                    .until(() -> dispatchAttempt(order) == attempt);

            redis.opsForZSet().remove(RedisKeys.DISPATCH_DELAYED, order.toString());
            // the READY job set the "recently enqueued" marker (TTL reconcile-min-age): drop it as if it had expired
            redis.delete(RedisKeys.dispatchEnqueued(order));
            maintenance.reconcileOnce(); // (or the background reconciler, whichever runs first)
            Awaitility.await().atMost(OFFER_WAIT).until(() -> dispatchAttempt(order) > attempt);
        } finally {
            redis.opsForZSet().remove(RedisKeys.DISPATCH_DELAYED, order.toString());
        }
    }

    // ---------------------------------------------------------------- review fixes (step 5)

    /**
     * Review nit: a decline after {@code expires_at} but before the sweeper settled the offer. The statement itself
     * (in a transaction that holds the offer row, so the sweeper's SKIP LOCKED cannot settle it meanwhile) matches
     * 0 rows; over HTTP the late decline is 409 OFFER_EXPIRED and the offer ends EXPIRED, never DECLINED.
     */
    @Test
    void aDeclineAfterExpiresAtIsRefusedEvenBeforeTheSweeperSettlesTheOffer() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(1, city, 300);
        UUID order = readyOrder(shop);
        UUID offer = awaitOfferId(rider, order);

        Integer rows = transactions.execute(status -> {
            jdbc.sql("SELECT id FROM offers WHERE id = :id FOR NO KEY UPDATE").param("id", offer)
                    .query(UUID.class).single(); // the sweeper skips this row while we hold it
            jdbc.sql("UPDATE offers SET expires_at = now() - interval '1 second' WHERE id = :id").param("id", offer)
                    .update();
            int declined = offerRepository.decline(offer, rider);
            status.setRollbackOnly();
            return declined;
        });
        assertThat(rows).as("decline of a PENDING offer past expires_at").isZero();
        assertThat(offerStatus(offer)).isEqualTo("PENDING");

        expireNow(offer);
        assertErrorEnvelope(decline(rider, offer), 409, "OFFER_EXPIRED");
        Awaitility.await().atMost(OFFER_WAIT).until(() -> offerStatus(offer).equals("EXPIRED"));
        assertThat(eventCount(order, "OFFER_DECLINED")).isZero();
        assertThat(eventCount(order, "OFFER_EXPIRED")).isEqualTo(1);
        assertThat(pendingOffers(rider)).isZero();
        assertDispatchInvariants(List.of(rider));
    }

    /**
     * Review item 3: the reconciler adds at most one job per order per reconcile-min-age. Every XADD sets the order's
     * "recently enqueued" marker; while it lives the reconciler skips the order (here an order id with no row: its
     * job is simply obsolete, so no retry interferes). Once the marker is gone it enqueues again.
     */
    @Test
    void theReconcilerEnqueuesAnOrderAtMostOncePerReconcileMinAge() {
        UUID order = UUID.randomUUID();

        DispatchQueue.ReconcileResult first = queue.reconcile(List.of(order));
        DispatchQueue.ReconcileResult second = queue.reconcile(List.of(order));
        DispatchQueue.ReconcileResult third = queue.reconcile(List.of(order));

        assertThat(first.enqueued()).isEqualTo(1);
        assertThat(second.enqueued()).isZero();
        assertThat(second.recent()).isEqualTo(1);
        assertThat(third.enqueued()).isZero();
        Long ttl = redis.getExpire(RedisKeys.dispatchEnqueued(order), TimeUnit.MILLISECONDS);
        assertThat(ttl).as("marker TTL = reconcile-min-age (10 s)").isBetween(1L, 10_000L);

        redis.delete(RedisKeys.dispatchEnqueued(order));
        assertThat(queue.reconcile(List.of(order)).enqueued()).isEqualTo(1);
        Awaitility.await().atMost(OFFER_WAIT).until(() -> streamEntriesFor(order) == 0);
    }

    /** Every enqueue path sets the marker: a direct enqueue (READY / decline / expiry) makes the reconciler skip. */
    @Test
    void anEnqueuedOrderIsNotReEnqueuedByTheReconcilerWhileItsMarkerLives() {
        UUID order = UUID.randomUUID();
        queue.enqueue(order, DispatchQueue.Trigger.OFFER_EXPIRED);

        DispatchQueue.ReconcileResult r = queue.reconcile(List.of(order));

        assertThat(r.enqueued()).isZero();
        assertThat(r.recent()).isEqualTo(1);
        Awaitility.await().atMost(OFFER_WAIT).until(() -> streamEntriesFor(order) == 0);
    }

    /**
     * Review item 3: a job that has already been delivered more than max-deliveries (5) times is dead-lettered by the
     * claimer: acknowledged and deleted without a dispatch round. Built in Redis like the dead-consumer test, with
     * XCLAIM RETRYCOUNT pushing the delivery count to 10.
     */
    @Test
    void aJobDeliveredTooOftenIsDeadLetteredByTheClaimer() {
        UUID order = UUID.randomUUID(); // no row: even if it were handled it could not offer anything
        String dead = "dead-consumer-" + UUID.randomUUID();
        long before = dispatchMetrics.snapshot().jobsDeadLettered();
        redis.execute(new DefaultRedisScript<>("""
                        local id = redis.call('XADD', KEYS[1], '*', 'order_id', ARGV[2], 'reason', 'RECONCILE')
                        local res = redis.call('XREADGROUP', 'GROUP', ARGV[1], ARGV[3], 'COUNT', 1000,
                                               'STREAMS', KEYS[1], '>')
                        local args = {'XCLAIM', KEYS[1], ARGV[1], ARGV[3], '0'}
                        local n = 0
                        if res then
                          for _, e in ipairs(res[1][2]) do
                            if e[1] ~= id then args[#args + 1] = e[1]; n = n + 1 end
                          end
                        end
                        if n > 0 then
                          -- entries of other tests grabbed by this read: claimable soon, normal delivery count
                          args[#args + 1] = 'IDLE'
                          args[#args + 1] = '120000'
                          redis.call(unpack(args))
                        end
                        redis.call('XCLAIM', KEYS[1], ARGV[1], ARGV[3], '0', id, 'IDLE', '120000', 'RETRYCOUNT', '10')
                        return id
                        """, String.class), List.of(RedisKeys.DISPATCH_JOBS), RedisKeys.DISPATCH_GROUP,
                order.toString(), dead);

        Awaitility.await().atMost(Duration.ofSeconds(9)).pollInterval(Duration.ofMillis(100))
                .until(() -> dispatchMetrics.snapshot().jobsDeadLettered() > before);
        Awaitility.await().atMost(Duration.ofSeconds(2)).until(() -> streamEntriesFor(order) == 0);
        assertThat(deadPending(dead)).isZero();
    }

    /**
     * Review item 4: {@code rider:{id}:orders} is rebuilt from Postgres. After real accepts, the held order's member is
     * deleted (a lost SADD) and a stale id plus a delivered order are added (lost SREMs); repair passes restore
     * exactly the held order.
     */
    @Test
    void theRiderOrdersRepairRestoresAMissingMemberAndRemovesStaleOnes() {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(2, city, 300);
        UUID held = readyOrder(shop);
        assertThat(accept(rider, awaitOfferId(rider, held)).status()).isEqualTo(200);
        UUID done = readyOrder(shop);
        assertThat(accept(rider, awaitOfferId(rider, done)).status()).isEqualTo(200);
        assertThat(setStatus(done, riderToken(rider), "PICKED_UP").status()).isEqualTo(200);
        assertThat(setStatus(done, riderToken(rider), "DELIVERED").status()).isEqualTo(200);
        String key = RedisKeys.riderOrders(rider);
        Awaitility.await().atMost(Duration.ofSeconds(2))
                .until(() -> redis.opsForSet().members(key), m -> Set.of(held.toString()).equals(m));

        UUID stale = UUID.randomUUID();
        redis.opsForSet().remove(key, held.toString());                // lost SADD
        redis.opsForSet().add(key, stale.toString(), done.toString()); // lost SREMs
        long before = dispatchMetrics.snapshot().riderOrdersRepaired();

        // full passes over the riders table until this rider's page was repaired (the background tick may also run)
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> {
            DispatchMaintenance.RepairResult r;
            do {
                r = maintenance.repairRiderOrdersOnce();
            } while (!r.wrapped());
            return Set.of(held.toString()).equals(redis.opsForSet().members(key));
        });
        assertThat(dispatchMetrics.snapshot().riderOrdersRepaired()).isGreaterThanOrEqualTo(before + 3);
    }

    /**
     * Review item 2: the consumers' connections come from their own factory whose command timeout (2 s) outlasts a
     * 1 s BLOCK, while the shared factory (300 ms, D18) gives up on the same blocking command. BLPOP on a key nobody
     * writes stands in for XREADGROUP BLOCK (it cannot steal a real job).
     */
    @Test
    void theConsumersReadConnectionOutlastsABlockThatTheSharedTimeoutWouldCut() {
        byte[] nobodyWrites = ("dispatch:test-block:" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        assertThat(streamReadConnections.commandTimeout()).isEqualTo(Duration.ofSeconds(2));
        try (RedisConnection c = streamReadConnections.getConnection()) {
            long start = System.nanoTime();
            assertThat(c.listCommands().bLPop(1, nobodyWrites)).as("empty after the block, no timeout").isNullOrEmpty();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(900));
        }
        try (RedisConnection c = sharedConnections.getConnection()) {
            assertThatThrownBy(() -> c.listCommands().bLPop(1, nobodyWrites))
                    .as("the shared 300 ms command timeout cuts a 1 s block")
                    .isInstanceOf(QueryTimeoutException.class);
        }
    }

    /**
     * Review item 7: a clean stop removes a consumer from the group only when it has nothing pending (atomic
     * check-and-delete: XGROUP DELCONSUMER would drop its pending entries, i.e. lose jobs).
     */
    @Test
    void aConsumerIsRemovedFromTheGroupOnlyWhenItHasNothingPending() {
        String idle = "idle-consumer-" + UUID.randomUUID();
        redis.execute(new DefaultRedisScript<>(
                "return redis.call('XGROUP', 'CREATECONSUMER', KEYS[1], ARGV[1], ARGV[2])", Long.class),
                List.of(RedisKeys.DISPATCH_JOBS), RedisKeys.DISPATCH_GROUP, idle);
        assertThat(consumerNames()).contains(idle);
        assertThat(queue.removeConsumerIfIdle(idle)).isEqualTo(1);
        assertThat(consumerNames()).doesNotContain(idle);

        UUID order = UUID.randomUUID(); // no row: harmless if it is ever handled
        String busy = "busy-consumer-" + UUID.randomUUID();
        String entryId = redis.execute(new DefaultRedisScript<>("""
                        local id = redis.call('XADD', KEYS[1], '*', 'order_id', ARGV[2], 'reason', 'RECONCILE')
                        local res = redis.call('XREADGROUP', 'GROUP', ARGV[1], ARGV[3], 'COUNT', 1000,
                                               'STREAMS', KEYS[1], '>')
                        if res then
                          for _, e in ipairs(res[1][2]) do
                            if e[1] ~= id then
                              -- another test's job grabbed by this read: hand it to the claimer quickly
                              redis.call('XCLAIM', KEYS[1], ARGV[1], ARGV[3], '0', e[1], 'IDLE', '120000')
                            end
                          end
                        end
                        return id
                        """, String.class), List.of(RedisKeys.DISPATCH_JOBS), RedisKeys.DISPATCH_GROUP,
                order.toString(), busy);
        assertThat(queue.removeConsumerIfIdle(busy)).as("it has a pending entry").isZero();
        assertThat(consumerNames()).contains(busy);

        queue.ack(List.of(entryId));
        Awaitility.await().atMost(Duration.ofSeconds(9)).until(() -> queue.removeConsumerIfIdle(busy) == 1);
        assertThat(consumerNames()).doesNotContain(busy);
    }

    // ---------------------------------------------------------------- helpers

    private UUID awaitOfferIdWithin(UUID rider, UUID order, Duration within) {
        JsonNode offer = Awaitility.await().atMost(within).pollInterval(Duration.ofMillis(100))
                .until(() -> offers(rider).stream().filter(o -> o.get("order_id").asString().equals(order.toString()))
                        .findFirst().orElse(null), o -> o != null);
        return UUID.fromString(offer.get("offer_id").asString());
    }

    private List<String> consumerNames() {
        return redis.opsForStream().consumers(RedisKeys.DISPATCH_JOBS, RedisKeys.DISPATCH_GROUP).stream()
                .map(c -> c.consumerName()).toList();
    }

    /** Entries of {@code dispatch:jobs} for the order (acknowledged entries are deleted). */
    private long streamEntriesFor(UUID order) {
        List<MapRecord<String, Object, Object>> all = redis.opsForStream().range(RedisKeys.DISPATCH_JOBS,
                Range.unbounded());
        return all == null ? 0 : all.stream().filter(r -> order.toString().equals(r.getValue().get("order_id")))
                .count();
    }

    private long deadPending(String consumer) {
        return redis.opsForStream().pending(RedisKeys.DISPATCH_JOBS, RedisKeys.DISPATCH_GROUP)
                .getPendingMessagesPerConsumer().getOrDefault(consumer, 0L);
    }
}

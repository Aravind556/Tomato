package com.tomato.live.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Step 5 races (G1). Many threads released together by a {@link CountDownLatch} start gate, then SQL invariants:
 * one ACCEPTED offer per order, the order's rider is that offer's rider, no rider over capacity, and the rider
 * counters equal what the offers / orders say.
 */
class DispatchRaceIT extends DispatchITBase {

    @Test
    void fiftyConcurrentAcceptsOfOneOfferChangeStateExactlyOnce() throws Exception {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(2, city, 300);
        UUID order = readyOrder(shop);
        UUID offer = awaitOfferId(rider, order);

        List<ApiResponse> results = concurrently(50, () -> accept(rider, offer));

        assertThat(results).allSatisfy(r -> assertThat(r.status()).as(r.raw()).isEqualTo(200));
        assertThat(results.stream().filter(r -> r.headers().getFirst("Idempotent-Replayed") == null).count())
                .as("exactly one accept changed state; the rest are idempotent replays").isEqualTo(1);
        // CONTEXT §2: a replay returns the same assignment body as the accept that won
        JsonNode winner = results.stream().filter(r -> r.headers().getFirst("Idempotent-Replayed") == null)
                .findFirst().orElseThrow().body();
        assertThat(results).allSatisfy(r -> assertThat(r.body()).as(r.raw()).isEqualTo(winner));
        assertThat(eventCount(order, "OFFER_ACCEPTED")).isEqualTo(1);
        assertThat(eventCount(order, "RIDER_ASSIGNED")).isEqualTo(1);
        assertThat(orderRider(order)).isEqualTo(rider);
        assertThat(activeLoad(rider)).isEqualTo(1);
        assertThat(pendingOffers(rider)).isZero();
        assertDispatchInvariants(List.of(rider));
    }

    @Test
    void acceptRacingCancelNeverLeaksTheRidersSlot() throws Exception {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(1, city, 300);
        String admin = adminToken();
        for (int i = 0; i < 10; i++) {
            UUID order = readyOrder(shop);
            UUID offer = awaitOfferId(rider, order);
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<ApiResponse> acc = pool.submit(() -> {
                    start.await();
                    return accept(rider, offer);
                });
                Future<ApiResponse> cancel = pool.submit(() -> {
                    start.await();
                    return setStatus(order, admin, "CANCELLED", "race");
                });
                start.countDown();
                ApiResponse a = acc.get(30, TimeUnit.SECONDS);
                ApiResponse c = cancel.get(30, TimeUnit.SECONDS);
                assertThat(c.status()).as(c.raw()).isEqualTo(200);
                if (a.status() == 200) {
                    assertThat(offerStatus(offer)).isEqualTo("ACCEPTED");
                    assertThat(eventCount(order, "RIDER_RELEASED")).isEqualTo(1);
                } else {
                    assertErrorEnvelope(a, 409, "ORDER_NOT_AVAILABLE");
                    assertThat(offerStatus(offer)).isEqualTo("CANCELLED");
                    assertThat(eventCount(order, "OFFER_CANCELLED")).isEqualTo(1);
                }
            } finally {
                pool.shutdownNow();
            }
            assertThat(dbStatus(order)).isEqualTo("CANCELLED");
            assertThat(activeLoad(rider)).as("iteration %d", i).isZero();
            assertThat(pendingOffers(rider)).as("iteration %d", i).isZero();
            assertDispatchInvariants(List.of(rider));
        }
    }

    @Test
    void acceptRacingExpiryHasExactlyOneWinner() throws Exception {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(1, city, 300);
        String admin = adminToken();
        int accepted = 0;
        int expired = 0;
        for (int i = 0; i < 15; i++) {
            UUID order = readyOrder(shop);
            UUID offer = awaitOfferId(rider, order);
            // expires_at lands around "now" (DB clock): some iterations accept first, some expire first
            int offsetMs = ThreadLocalRandom.current().nextInt(-20, 60);
            jdbc.sql("UPDATE offers SET expires_at = now() + make_interval(secs => :s) WHERE id = :id")
                    .param("s", offsetMs / 1000.0).param("id", offer).update();
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<ApiResponse> acc = pool.submit(() -> {
                    start.await();
                    return accept(rider, offer);
                });
                Future<?> sweep = pool.submit(() -> {
                    start.await();
                    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300);
                    while (System.nanoTime() < deadline && "PENDING".equals(offerStatus(offer))) {
                        maintenance.expireOnce();
                    }
                    return null;
                });
                start.countDown();
                ApiResponse a = acc.get(30, TimeUnit.SECONDS);
                sweep.get(30, TimeUnit.SECONDS);
                Awaitility.await().atMost(OFFER_WAIT).until(() -> !"PENDING".equals(offerStatus(offer)));
                String status = offerStatus(offer);
                if (a.status() == 200) {
                    accepted++;
                    assertThat(status).isEqualTo("ACCEPTED");
                    assertThat(orderRider(order)).isEqualTo(rider);
                    assertThat(eventCount(order, "OFFER_EXPIRED")).isZero();
                } else {
                    expired++;
                    assertErrorEnvelope(a, 409, "OFFER_EXPIRED");
                    assertThat(status).isEqualTo("EXPIRED");
                    assertThat(orderRider(order)).isNull();
                    assertThat(eventCount(order, "OFFER_EXPIRED")).isEqualTo(1);
                    assertThat(eventCount(order, "OFFER_ACCEPTED")).isZero();
                }
            } finally {
                pool.shutdownNow();
            }
            assertDispatchInvariants(List.of(rider));
            assertThat(setStatus(order, admin, "CANCELLED", "race cleanup").status()).isEqualTo(200);
            assertThat(activeLoad(rider)).isZero();
            assertThat(pendingOffers(rider)).isZero();
        }
        assertThat(accepted + expired).isEqualTo(15);
    }

    @Test
    void aCapacityOneRiderNeverHoldsTwoOffers() throws Exception {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(1, city, 300);
        List<UUID> orders = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            orders.add(placedPaidAccepted(shop));
        }
        // all five become READY at once: five dispatch rounds compete for one slot
        AtomicInteger next = new AtomicInteger();
        List<ApiResponse> readies = concurrently(5,
                () -> setStatus(orders.get(next.getAndIncrement()), shop.restaurantToken(), "READY"));
        assertThat(readies).allSatisfy(r -> assertThat(r.status()).as(r.raw()).isEqualTo(200));

        Awaitility.await().atMost(OFFER_WAIT).until(() -> offers(rider).size() == 1);
        assertThat(pendingOffers(rider)).isEqualTo(1);
        UUID offered = UUID.fromString(offers(rider).getFirst().get("order_id").asString());
        UUID offer = UUID.fromString(offers(rider).getFirst().get("offer_id").asString());
        assertThat(accept(rider, offer).status()).isEqualTo(200);

        // the others keep retrying (ALL_RIDERS_FULL) but the full rider gets nothing
        for (UUID o : orders) {
            if (!o.equals(offered)) {
                Awaitility.await().atMost(OFFER_WAIT).until(() -> !payloads(o, "DISPATCH_RETRY_SCHEDULED").isEmpty());
            }
        }
        assertThat(jdbc.sql("SELECT count(*) FROM offers WHERE rider_id = :r AND status = 'PENDING'")
                .param("r", rider).query(Integer.class).single()).isZero();
        assertThat(activeLoad(rider)).isEqualTo(1);
        assertDispatchInvariants(List.of(rider));
    }

    /**
     * Load-shaped race: 60 READY orders, 20 riders of capacity 2 (40 slots) that poll their offers and accept
     * everything concurrently. Exactly 40 orders end up assigned, no rider ever over capacity, all invariants hold.
     */
    @Test
    void manyOrdersAndRidersNeverOverAssign() throws Exception {
        City city = newCity();
        Shop shop = newShop(city);
        List<UUID> riders = new ArrayList<>();
        Map<UUID, City> position = new HashMap<>();
        for (int i = 0; i < 20; i++) {
            UUID r = insertRider(2);
            ThreadLocalRandom rnd = ThreadLocalRandom.current();
            City at = city.offset(rnd.nextDouble(-2_500, 2_500), rnd.nextDouble(-2_500, 2_500));
            ping(r, at);
            riders.add(r);
            position.put(r, at);
        }
        List<UUID> orders = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            orders.add(placedPaidAccepted(shop));
        }

        AtomicBoolean stop = new AtomicBoolean();
        ConcurrentHashMap<UUID, Integer> acceptedBy = new ConcurrentHashMap<>();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(riders.size() + 10);
        List<Future<?>> riderLoops = new ArrayList<>();
        try {
            for (UUID r : riders) {
                riderLoops.add(pool.submit(() -> {
                    start.await();
                    long nextPing = System.nanoTime();
                    while (!stop.get()) {
                        if (System.nanoTime() - nextPing >= 0) { // stay live: the sweep window is 60 s
                            ping(r, position.get(r));
                            nextPing += TimeUnit.SECONDS.toNanos(5);
                        }
                        for (JsonNode o : offers(r)) {
                            ApiResponse res = accept(r, UUID.fromString(o.get("offer_id").asString()));
                            if (res.status() == 200) {
                                acceptedBy.merge(r, 1, Integer::sum);
                            }
                        }
                        Thread.sleep(20); // a rider app polling its offers
                    }
                    return null;
                }));
            }
            // the restaurant marks all orders READY concurrently (10 threads)
            List<Future<?>> readies = new ArrayList<>();
            for (int t = 0; t < 10; t++) {
                int from = t;
                readies.add(pool.submit(() -> {
                    start.await();
                    for (int i = from; i < orders.size(); i += 10) {
                        assertThat(setStatus(orders.get(i), shop.restaurantToken(), "READY").status()).isEqualTo(200);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : readies) {
                f.get(60, TimeUnit.SECONDS);
            }
            Awaitility.await().atMost(Duration.ofSeconds(45)).pollInterval(Duration.ofMillis(200))
                    .until(() -> assignedCount(orders) == 40);
        } finally {
            stop.set(true);
            for (Future<?> f : riderLoops) {
                f.get(30, TimeUnit.SECONDS);
            }
            pool.shutdownNow();
        }

        assertThat(assignedCount(orders)).isEqualTo(40);
        for (UUID r : riders) {
            assertThat(activeLoad(r)).as("rider %s", r).isEqualTo(2);
            assertThat(acceptedBy.getOrDefault(r, 0)).as("rider %s", r).isEqualTo(2);
        }
        assertDispatchInvariants(riders);
        assertThat(jdbc.sql("""
                        SELECT count(*) FROM orders o
                         WHERE o.id = ANY(CAST(:ids AS uuid[])) AND o.rider_id IS NOT NULL
                           AND NOT EXISTS (SELECT 1 FROM offers f
                                            WHERE f.order_id = o.id AND f.rider_id = o.rider_id
                                              AND f.status = 'ACCEPTED')""")
                .param("ids", "{" + String.join(",", orders.stream().map(UUID::toString).toList()) + "}")
                .query(Integer.class).single()).as("assigned without an accepted offer").isZero();
    }

    // ---------------------------------------------------------------- QA additions (step 5)

    /**
     * PRD §6 G1 at full scale: 300 orders go READY concurrently (20 threads) with 100 riders of capacity 2 (200 slots)
     * and the 8 dispatch workers. Riders behave like the simulator: they ping every ~5 s, poll their offers every
     * ~200 ms, decline about 1 offer in 10 (the order moves on at once) and accept the rest. A sampler checks the full
     * invariant set every 100 ms WHILE the race runs (single-statement snapshot), not only at the end. Exactly 200
     * orders end up assigned, every rider holds exactly 2, and the admin invariants endpoint reports 0/0.
     */
    @Test
    void prdScaleThreeHundredOrdersAndHundredRidersOfCapacityTwoNeverOverAssign() throws Exception {
        int riderCount = 100;
        int orderCount = 300;
        int capacity = 2;
        int slots = riderCount * capacity;
        City city = newCity();
        Shop shop = newShop(city);
        List<UUID> riders = new ArrayList<>();
        Map<UUID, City> position = new HashMap<>();
        for (int i = 0; i < riderCount; i++) {
            UUID r = insertRider(capacity);
            ThreadLocalRandom rnd = ThreadLocalRandom.current();
            City at = city.offset(rnd.nextDouble(-2_500, 2_500), rnd.nextDouble(-2_500, 2_500));
            ping(r, at);
            riders.add(r);
            position.put(r, at);
        }

        ExecutorService pool = Executors.newFixedThreadPool(riderCount + 32);
        AtomicBoolean stop = new AtomicBoolean();
        List<Future<?>> background = new ArrayList<>();
        ConcurrentHashMap<UUID, Integer> acceptedBy = new ConcurrentHashMap<>();
        ConcurrentLinkedQueue<String> unexpected = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<String> violations = new ConcurrentLinkedQueue<>();
        LongAdder declines = new LongAdder();
        LongAdder samples = new LongAdder();
        List<UUID> orders = new ArrayList<>();
        try {
            // set-up in parallel: PLACED -> paid -> ACCEPTED (nothing is dispatched yet)
            List<Future<List<UUID>>> setUp = new ArrayList<>();
            for (int t = 0; t < 10; t++) {
                setUp.add(pool.submit(() -> {
                    List<UUID> mine = new ArrayList<>();
                    for (int i = 0; i < orderCount / 10; i++) {
                        mine.add(placedPaidAccepted(shop));
                    }
                    return mine;
                }));
            }
            for (Future<List<UUID>> f : setUp) {
                orders.addAll(f.get(120, TimeUnit.SECONDS));
            }
            assertThat(orders).hasSize(orderCount);

            CountDownLatch start = new CountDownLatch(1);
            for (UUID r : riders) {
                background.add(pool.submit(() -> {
                    start.await();
                    Set<UUID> seen = new HashSet<>();
                    long nextPing = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                            ThreadLocalRandom.current().nextLong(5_000));
                    while (!stop.get()) {
                        if (System.nanoTime() - nextPing >= 0) {
                            ping(r, position.get(r));
                            nextPing += TimeUnit.SECONDS.toNanos(5);
                        }
                        for (JsonNode o : offers(r)) {
                            UUID offer = UUID.fromString(o.get("offer_id").asString());
                            if (seen.add(offer) && ThreadLocalRandom.current().nextInt(10) == 0) {
                                ApiResponse d = decline(r, offer);
                                if (d.status() == 200) {
                                    declines.increment();
                                } else {
                                    unexpected.add("decline " + offer + ": " + d.raw());
                                }
                                continue;
                            }
                            ApiResponse a = accept(r, offer);
                            if (a.status() == 200 && a.headers().getFirst("Idempotent-Replayed") == null) {
                                acceptedBy.merge(r, 1, Integer::sum);
                            } else {
                                unexpected.add("accept " + offer + ": HTTP " + a.status() + " " + a.raw());
                            }
                        }
                        Thread.sleep(150 + ThreadLocalRandom.current().nextInt(100));
                    }
                    return null;
                }));
            }
            background.add(pool.submit(() -> {
                start.await();
                while (!stop.get()) {
                    violations.addAll(invariantViolations(riders));
                    samples.increment();
                    Thread.sleep(100);
                }
                return null;
            }));
            // the restaurant marks all 300 READY concurrently (20 threads)
            List<Future<?>> readies = new ArrayList<>();
            for (int t = 0; t < 20; t++) {
                int from = t;
                readies.add(pool.submit(() -> {
                    start.await();
                    for (int i = from; i < orders.size(); i += 20) {
                        ApiResponse res = setStatus(orders.get(i), shop.restaurantToken(), "READY");
                        assertThat(res.status()).as(res.raw()).isEqualTo(200);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : readies) {
                f.get(60, TimeUnit.SECONDS);
            }
            Awaitility.await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(250))
                    .until(() -> assignedCount(orders) == slots);
        } finally {
            stop.set(true);
            Exception first = null;
            for (Future<?> f : background) {
                try {
                    f.get(30, TimeUnit.SECONDS);
                } catch (Exception e) {
                    first = first == null ? e : first;
                }
            }
            pool.shutdownNow();
            if (first != null) {
                throw first;
            }
        }

        assertThat(violations).as("invariant violations seen while the race ran").isEmpty();
        assertThat(declines.sum()).as("the decline path was exercised").isPositive();
        assertThat(samples.sum()).as("the sampler really ran").isPositive();
        assertThat(unexpected).as("every accept / decline of a live own offer succeeds").isEmpty();
        assertThat(assignedCount(orders)).isEqualTo(slots);
        for (UUID r : riders) {
            assertThat(activeLoad(r)).as("rider %s", r).isEqualTo(capacity);
            assertThat(pendingOffers(r)).as("rider %s", r).isZero();
            assertThat(acceptedBy.getOrDefault(r, 0)).as("rider %s", r).isEqualTo(capacity);
        }
        assertThat(jdbc.sql("""
                        SELECT count(*) FROM order_events
                         WHERE order_id = ANY(CAST(:ids AS uuid[])) AND type = 'OFFER_ACCEPTED'""")
                .param("ids", uuidArray(orders)).query(Integer.class).single()).isEqualTo(slots);
        assertThat(jdbc.sql("""
                        SELECT count(*) FROM (SELECT order_id FROM order_events
                                               WHERE order_id = ANY(CAST(:ids AS uuid[])) AND type = 'RIDER_ASSIGNED'
                                               GROUP BY order_id HAVING count(*) > 1) x""")
                .param("ids", uuidArray(orders)).query(Integer.class).single()).as("assigned twice").isZero();
        assertDispatchInvariants(riders);
        assertAdminInvariantsZero();
    }

    /**
     * PRD §6: accept vs expiry around the boundary. Each iteration is a fresh rider / order / offer
     * (SQL fixtures: no dispatch round, no HTTP set-up) whose {@code expires_at} is set a random -10..+100 ms from now
     * on the DB clock; the rider's accept (HTTP) races a tight loop of the expiry sweeper (and the background one).
     * Exactly one side wins, every time, and the counters follow the winner. Both outcomes must occur (proof that
     * the iterations really straddle the boundary).
     * <p>
     * Iterations: default 200 so the regular suite stays fast (each iteration is ~10 SQL statements, one HTTP accept
     * and a sweep loop; an expired one also adds a cleanup cancel). The PRD's 500 run on demand:
     * {@code mvn -q verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=DispatchRaceIT
     * -Ddispatch.race.iterations=500}.
     */
    @Test
    void acceptVersusExpiryAtTheDbClockBoundaryHasExactlyOneWinner() throws Exception {
        int iterations = Integer.getInteger("dispatch.race.iterations", 200);
        City city = newCity();
        Shop shop = newShop(city);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        int accepted = 0;
        int expired = 0;
        try {
            for (int i = 0; i < iterations; i++) {
                UUID rider = insertRider(1);
                jdbc.sql("UPDATE riders SET pending_offers = 1 WHERE id = :id").param("id", rider).update();
                UUID order = insertOrder(shop.customer(), shop.restaurant(), null, "READY", "k-" + UUID.randomUUID());
                int offsetMs = ThreadLocalRandom.current().nextInt(-10, 100);
                UUID offer = jdbc.sql("""
                                INSERT INTO offers (order_id, rider_id, status, distance_m, expires_at)
                                VALUES (:o, :r, 'PENDING', 500, statement_timestamp() + make_interval(secs => :s))
                                RETURNING id""")
                        .param("o", order).param("r", rider).param("s", offsetMs / 1000.0)
                        .query(UUID.class).single();

                CountDownLatch start = new CountDownLatch(1);
                Future<ApiResponse> acc = pool.submit(() -> {
                    start.await();
                    return accept(rider, offer);
                });
                Future<?> sweep = pool.submit(() -> {
                    start.await();
                    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
                    while (System.nanoTime() < deadline && "PENDING".equals(offerStatus(offer))) {
                        maintenance.expireOnce();
                    }
                    return null;
                });
                start.countDown();
                ApiResponse a = acc.get(30, TimeUnit.SECONDS);
                sweep.get(30, TimeUnit.SECONDS);
                Awaitility.await().atMost(OFFER_WAIT).pollInterval(Duration.ofMillis(20))
                        .until(() -> !"PENDING".equals(offerStatus(offer)));

                String status = offerStatus(offer);
                String it = "iteration " + i + " offset " + offsetMs + " ms";
                if (a.status() == 200) {
                    accepted++;
                    assertThat(a.headers().getFirst("Idempotent-Replayed")).as(it).isNull();
                    assertThat(status).as(it).isEqualTo("ACCEPTED");
                    assertThat(orderRider(order)).as(it).isEqualTo(rider);
                    assertThat(activeLoad(rider)).as(it).isEqualTo(1);
                    assertThat(eventCount(order, "OFFER_ACCEPTED")).as(it).isEqualTo(1);
                    assertThat(eventCount(order, "OFFER_EXPIRED")).as(it).isZero();
                    assertThat(eventCount(order, "OFFER_LATE_ACCEPT_REJECTED")).as(it).isZero();
                    assertThat(jdbc.sql("SELECT responded_at < expires_at FROM offers WHERE id = :id")
                            .param("id", offer).query(Boolean.class).single())
                            .as("%s: a winning accept happened before expires_at (DB clock)", it).isTrue();
                } else {
                    expired++;
                    assertErrorEnvelope(a, 409, "OFFER_EXPIRED");
                    assertThat(status).as(it).isEqualTo("EXPIRED");
                    assertThat(orderRider(order)).as(it).isNull();
                    assertThat(activeLoad(rider)).as(it).isZero();
                    assertThat(eventCount(order, "OFFER_EXPIRED")).as(it).isEqualTo(1);
                    assertThat(eventCount(order, "OFFER_ACCEPTED")).as(it).isZero();
                    assertThat(eventCount(order, "RIDER_ASSIGNED")).as(it).isZero();
                    assertThat(eventCount(order, "OFFER_LATE_ACCEPT_REJECTED")).as(it).isEqualTo(1);
                    assertThat(payloads(order, "OFFER_LATE_ACCEPT_REJECTED").getFirst().get("late_by_ms").asLong())
                            .as(it).isGreaterThanOrEqualTo(0);
                    track(order); // the expiry re-enqueued it: cancelled after the test
                }
                assertThat(pendingOffers(rider)).as(it).isZero();
                assertThat(invariantViolations(List.of(rider))).as(it).isEmpty();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(accepted + expired).isEqualTo(iterations);
        if (iterations >= 100) {
            assertThat(accepted).as("some accepts won (accepted=%d expired=%d)", accepted, expired).isPositive();
            assertThat(expired).as("some expiries won (accepted=%d expired=%d)", accepted, expired).isPositive();
        }
    }

    /**
     * Two DIFFERENT riders and one order. An order holds one PENDING offer at a time, so the race that matters is:
     * rider A's offer expires, the order moves to rider B, then A's late accepts race B's accepts (5 + 5 threads).
     * Exactly one assignment, always to B; A's accepts are all 409 OFFER_EXPIRED and logged.
     */
    @Test
    void aLateAcceptOfTheFirstRiderNeverBeatsTheRiderTheOrderMovedTo() throws Exception {
        City city = newCity();
        Shop shop = newShop(city);
        UUID first = pingedRider(1, city, 300);
        UUID second = pingedRider(1, city, 1_500);
        String admin = adminToken();
        for (int i = 0; i < 10; i++) {
            UUID order = readyOrder(shop);
            UUID offerA = awaitOfferId(first, order);
            expireNow(offerA);
            UUID offerB = awaitOfferId(second, order); // swept within ~1 s and re-offered to the next rider
            AtomicInteger n = new AtomicInteger();
            List<Map.Entry<Boolean, ApiResponse>> results = concurrently(10, () -> {
                boolean a = n.getAndIncrement() % 2 == 0;
                return Map.entry(a, a ? accept(first, offerA) : accept(second, offerB));
            });
            String it = "iteration " + i;
            List<ApiResponse> fromA = results.stream().filter(Map.Entry::getKey).map(Map.Entry::getValue).toList();
            List<ApiResponse> fromB = results.stream().filter(e -> !e.getKey()).map(Map.Entry::getValue).toList();
            assertThat(fromA).hasSize(5).allSatisfy(r -> assertErrorEnvelope(r, 409, "OFFER_EXPIRED"));
            assertThat(fromB).hasSize(5).allSatisfy(r -> assertThat(r.status()).as(r.raw()).isEqualTo(200));
            assertThat(fromB.stream().filter(r -> r.headers().getFirst("Idempotent-Replayed") == null).count())
                    .as(it).isEqualTo(1);
            assertThat(orderRider(order)).as(it).isEqualTo(second);
            assertThat(eventCount(order, "OFFER_ACCEPTED")).as(it).isEqualTo(1);
            assertThat(eventCount(order, "OFFER_LATE_ACCEPT_REJECTED")).as(it).isEqualTo(5);
            assertThat(offerStatus(offerA)).as(it).isEqualTo("EXPIRED");
            assertDispatchInvariants(List.of(first, second));
            assertThat(activeLoad(first)).as(it).isZero();
            assertThat(activeLoad(second)).as(it).isEqualTo(1);

            assertThat(setStatus(order, admin, "CANCELLED", "race cleanup").status()).isEqualTo(200);
            assertThat(activeLoad(second)).as(it).isZero();
        }
    }

    /**
     * Deterministic: two workers park at the conditional reservation of the SAME capacity-1 rider (its row is locked
     * by the test), then race for the one slot when the lock is released. Exactly one offer survives; the loser's
     * offer INSERT is rolled back with its lost reservation and its order waits with ALL_RIDERS_FULL.
     */
    @Test
    void twoWorkersReservingTheLastSlotOfOneRiderOnlyOneWins() throws Exception {
        City city = newCity();
        Shop shop = newShop(city);
        UUID rider = pingedRider(1, city, 300);
        UUID o1 = placedPaidAccepted(shop);
        UUID o2 = placedPaidAccepted(shop);
        try (Connection lock = lockConnection()) {
            lockRiderRows(lock, rider);
            assertThat(setStatus(o1, shop.restaurantToken(), "READY").status()).isEqualTo(200);
            assertThat(setStatus(o2, shop.restaurantToken(), "READY").status()).isEqualTo(200);
            awaitBlocked(RESERVE_SQL, 2); // both rounds are inside their offer transaction, at the reservation
            lock.commit();
        }

        Awaitility.await().atMost(OFFER_WAIT).until(() -> offerCount(o1, rider) + offerCount(o2, rider) == 1
                && (!payloads(o1, "DISPATCH_RETRY_SCHEDULED").isEmpty()
                    || !payloads(o2, "DISPATCH_RETRY_SCHEDULED").isEmpty()));
        UUID winner = offerCount(o1, rider) == 1 ? o1 : o2;
        UUID loser = winner.equals(o1) ? o2 : o1;
        assertThat(offerCount(loser, rider)).as("the loser's INSERT was rolled back").isZero();
        assertThat(payloads(loser, "DISPATCH_RETRY_SCHEDULED").getFirst().get("reason").asString())
                .isEqualTo("ALL_RIDERS_FULL");
        assertThat(payloads(loser, "OFFER_CREATED")).isEmpty();
        assertThat(pendingOffers(rider)).isEqualTo(1);
        assertThat(offers(rider)).hasSize(1);
        assertDispatchInvariants(List.of(rider));
    }

    /**
     * Deterministic: the nearest rider goes offline between the candidate search (it was eligible) and the
     * reservation (the round is parked on its row, then the test flips it offline and releases). The conditional
     * reservation refuses it, that offer transaction rolls back completely (no offer row, no attempt, no event) and
     * the next candidate gets the offer.
     */
    @Test
    void aRiderThatWentOfflineBetweenSearchAndReservationIsSkipped() throws Exception {
        City city = newCity();
        Shop shop = newShop(city);
        UUID near = pingedRider(1, city, 300);
        UUID far = pingedRider(1, city, 1_500);
        UUID order = placedPaidAccepted(shop);
        try (Connection lock = lockConnection()) {
            lockRiderRows(lock, near);
            assertThat(setStatus(order, shop.restaurantToken(), "READY").status()).isEqualTo(200);
            awaitBlocked(RESERVE_SQL, 1);
            assertThat(execute(lock, "UPDATE riders SET online = false WHERE id = ?", near)).isEqualTo(1);
            lock.commit();
        }

        UUID offer = awaitOfferId(far, order);
        assertThat(offerCount(order, near)).as("the offer INSERT for the offline rider was rolled back").isZero();
        assertThat(pendingOffers(near)).isZero();
        List<JsonNode> created = payloads(order, "OFFER_CREATED");
        assertThat(created).hasSize(1);
        assertThat(created.getFirst().get("offer_id").asString()).isEqualTo(offer.toString());
        assertThat(created.getFirst().get("rider_id").asString()).isEqualTo(far.toString());
        assertThat(created.getFirst().get("attempt").asInt()).isEqualTo(1);
        assertThat(eventCount(order, "DISPATCH_STARTED")).isEqualTo(1);
        assertThat(dispatchAttempt(order)).isEqualTo(1);
        assertDispatchInvariants(List.of(near, far));
    }

    private int assignedCount(List<UUID> orders) {
        return jdbc.sql("SELECT count(*) FROM orders WHERE id = ANY(CAST(:ids AS uuid[])) AND rider_id IS NOT NULL")
                .param("ids", uuidArray(orders)).query(Integer.class).single();
    }
}

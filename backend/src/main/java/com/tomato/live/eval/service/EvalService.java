package com.tomato.live.eval.service;

import com.tomato.live.restaurants.entity.Restaurant;
import com.tomato.live.restaurants.repository.RestaurantRepository;
import com.tomato.live.riders.entity.Rider;
import com.tomato.live.riders.repository.LocationStore;
import com.tomato.live.riders.repository.RiderRepository;
import com.tomato.live.auth.entity.User;
import com.tomato.live.auth.repository.UserRepository;
import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.security.JwtService;
import com.tomato.live.common.security.Role;
import com.tomato.live.eval.dto.EvalDtos.Actor;
import com.tomato.live.eval.dto.EvalDtos.EvalActorsRequest;
import com.tomato.live.eval.dto.EvalDtos.EvalActorsResponse;
import com.tomato.live.eval.dto.EvalDtos.Near;
import com.tomato.live.eval.dto.EvalDtos.RiderActor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Creates grader actors: users plus restaurant / rider rows in one transaction (JPA batch inserts),
 * then, after commit, seeds the riders into Redis like a first ping ({@code riders:geo},
 * {@code riders:last_seen} on the Redis clock, {@code rider:{id}} lat / lng / {@code seeded_at}, no {@code ts}).
 * The response shape is frozen.
 * <p>
 * D19: a seeded rider that never pings stays online (live in Redis, online in Postgres, in GEO) for
 * {@code app.riders.never-pinged-offline-after} (default 10 min) instead of the 60 s offline window, so a grader
 * that creates riders and only later (or never) pings still finds them. Its first ping puts it on the normal
 * 60 s window. Dispatch (step 5) prefers riders that have pinged.
 */
@Service
@ConditionalOnBooleanProperty(name = "app.eval.enabled")
public class EvalService {

    private static final Logger log = LoggerFactory.getLogger(EvalService.class);

    /** Used when the request has no {@code near}: Bengaluru city centre. */
    static final Near DEFAULT_NEAR = new Near(12.9716, 77.5946);
    static final double RESTAURANT_RADIUS_M = 3_000;
    static final double RIDER_RADIUS_M = 2_000;
    static final int MIN_PREP_MINUTES = 10;
    static final int MAX_PREP_MINUTES = 20;
    private static final double METERS_PER_DEGREE_LAT = 111_320.0;

    private final UserRepository users;
    private final RiderRepository riders;
    private final RestaurantRepository restaurants;
    private final LocationStore locationStore;
    private final TransactionTemplate tx;
    private final JwtService jwtService;
    /** Riders per seed script call ({@code app.riders.eval-seed-chunk}). */
    private final int seedChunk;

    public EvalService(UserRepository users, RiderRepository riders, RestaurantRepository restaurants,
                       LocationStore locationStore, TransactionTemplate tx, JwtService jwtService,
                       AppProperties properties) {
        this.users = users;
        this.riders = riders;
        this.restaurants = restaurants;
        this.locationStore = locationStore;
        this.tx = tx;
        this.jwtService = jwtService;
        this.seedChunk = properties.riders().evalSeedChunk();
    }

    /**
     * Not one big {@code @Transactional} method on purpose: the Redis clock is read BEFORE the transaction and
     * the riders are seeded into Redis AFTER it commits, so no DB connection is held across a Redis call and
     * dispatch never sees a rider whose row is not committed.
     * <p>
     * Redis failures:
     * <ul>
     *   <li>Redis TIME unavailable (breaker OPEN, Redis down) → 503 before ANY DB write: nothing is created.</li>
     *   <li>the seed fails AFTER the commit → still 200 with the normal body, because the actors exist and the
     *       caller would otherwise lose their tokens. The riders are online in Postgres but not in Redis; they
     *       become dispatchable on their first ping (ping.lua adds them to {@code riders:last_seen} /
     *       {@code riders:geo}; the flush finds them already online). Reconcile does not flip them offline before
     *       that: their {@code last_seen_at} is the Redis-TIME instant read above, and reconcile's offline UPDATE
     *       skips riders whose {@code last_seen_at} is within the offline window ({@code markOfflineIfQuiet}).
     *       In this failure case only, riders not pinged within the normal offline window go offline like any
     *       silent rider (the never-pinged window of D19 lives in Redis, which never got them).</li>
     * </ul>
     */
    public EvalActorsResponse createActors(EvalActorsRequest request) {
        Near near = request.near() != null ? request.near() : DEFAULT_NEAR;
        int capacity = request.capacity();
        ThreadLocalRandom random = ThreadLocalRandom.current();

        List<User> newUsers = new ArrayList<>();
        List<Restaurant> newRestaurants = new ArrayList<>();
        List<Rider> newRiders = new ArrayList<>();
        List<LocationStore.Seed> seeds = new ArrayList<>();
        List<UUID> customerIds = new ArrayList<>();

        // Riders are seeded like a first ping: seeded at Redis now, and Postgres last_seen_at is the same real
        // instant, written online = true in the same insert batch (no came-online flush needed). The Redis
        // liveness score is shifted by LocationStore.seed for the never-pinged window (D19).
        long nowMillis = request.riderCount() > 0 ? locationStore.redisNowMillis() : 0L;
        Instant lastSeen = Instant.ofEpochMilli(nowMillis);

        for (int i = 1; i <= request.restaurantCount(); i++) {
            UUID id = UUID.randomUUID();
            double[] p = randomPointWithin(near.lat(), near.lng(), RESTAURANT_RADIUS_M, random);
            String name = "Eval Restaurant " + i;
            newUsers.add(new User(id, Role.RESTAURANT, name));
            newRestaurants.add(new Restaurant(id, name, p[0], p[1],
                    random.nextInt(MIN_PREP_MINUTES, MAX_PREP_MINUTES + 1)));
        }
        for (int i = 1; i <= request.riderCount(); i++) {
            UUID id = UUID.randomUUID();
            double[] p = randomPointWithin(near.lat(), near.lng(), RIDER_RADIUS_M, random);
            newUsers.add(new User(id, Role.RIDER, "Eval Rider " + i));
            newRiders.add(new Rider(id, capacity, true, lastSeen));
            seeds.add(new LocationStore.Seed(id, p[0], p[1]));
        }
        for (int i = 1; i <= request.customerCount(); i++) {
            UUID id = UUID.randomUUID();
            newUsers.add(new User(id, Role.CUSTOMER, "Eval Customer " + i));
            customerIds.add(id);
        }

        tx.executeWithoutResult(status -> {
            // Users first (riders / restaurants reference them); the entities have no associations, so
            // Hibernate cannot order the batches by itself.
            users.saveAll(newUsers);
            users.flush();
            restaurants.saveAll(newRestaurants);
            riders.saveAll(newRiders);
        });

        // The hot index only after commit: dispatch must never see a rider whose row is not committed.
        if (!seeds.isEmpty()) {
            try {
                locationStore.seed(seeds, nowMillis, seedChunk);
            } catch (RuntimeException e) {
                // committed already: answer 200 so the tokens are not lost (see the method doc)
                log.warn("event=eval_seed_failed riders={} reason={} fallback=first_ping", seeds.size(),
                        e.getClass().getSimpleName());
            }
        }

        var response = new EvalActorsResponse(
                newRiders.stream().map(r -> new RiderActor(r.getId(),
                        jwtService.issue(r.getId(), Role.RIDER), r.getCapacity())).toList(),
                newRestaurants.stream().map(r -> new Actor(r.getId(),
                        jwtService.issue(r.getId(), Role.RESTAURANT))).toList(),
                customerIds.stream().map(id -> new Actor(id, jwtService.issue(id, Role.CUSTOMER))).toList());
        log.info("event=eval_actors_created riders={} restaurants={} customers={} rider_capacity={} near_lat={} near_lng={}",
                newRiders.size(), newRestaurants.size(), customerIds.size(), capacity, near.lat(), near.lng());
        return response;
    }

    /** Uniformly random point within {@code radiusM} metres of (lat, lng); returns {lat, lng}. */
    static double[] randomPointWithin(double lat, double lng, double radiusM, ThreadLocalRandom random) {
        double r = radiusM * Math.sqrt(random.nextDouble());
        double theta = random.nextDouble() * 2 * Math.PI;
        double dLat = (r * Math.cos(theta)) / METERS_PER_DEGREE_LAT;
        double dLng = (r * Math.sin(theta)) / (METERS_PER_DEGREE_LAT * Math.cos(Math.toRadians(lat)));
        double outLat = Math.max(-90, Math.min(90, lat + dLat));
        double outLng = lng + dLng;
        if (outLng > 180) {
            outLng -= 360;
        } else if (outLng < -180) {
            outLng += 360;
        }
        return new double[] {outLat, outLng};
    }
}

package com.tomato.live.eval.service;

import com.tomato.live.restaurants.entity.Restaurant;
import com.tomato.live.restaurants.repository.RestaurantRepository;
import com.tomato.live.riders.entity.Rider;
import com.tomato.live.riders.repository.RiderRepository;
import com.tomato.live.auth.entity.User;
import com.tomato.live.auth.repository.UserRepository;
import com.tomato.live.common.config.RedisKeys;
import com.tomato.live.common.security.JwtService;
import com.tomato.live.common.security.Role;
import com.tomato.live.eval.dto.EvalDtos.Actor;
import com.tomato.live.eval.dto.EvalDtos.EvalActorsRequest;
import com.tomato.live.eval.dto.EvalDtos.EvalActorsResponse;
import com.tomato.live.eval.dto.EvalDtos.Near;
import com.tomato.live.eval.dto.EvalDtos.RiderActor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.DefaultTypedTuple;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations.TypedTuple;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Creates grader actors: users plus restaurant / rider rows in one transaction (JPA batch inserts),
 * then, after commit, puts riders into {@code riders:geo} and {@code riders:last_seen}.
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
    private final StringRedisTemplate redis;
    private final JwtService jwtService;

    public EvalService(UserRepository users, RiderRepository riders, RestaurantRepository restaurants,
                       StringRedisTemplate redis, JwtService jwtService) {
        this.users = users;
        this.riders = riders;
        this.restaurants = restaurants;
        this.redis = redis;
        this.jwtService = jwtService;
    }

    @Transactional
    public EvalActorsResponse createActors(EvalActorsRequest request) {
        Near near = request.near() != null ? request.near() : DEFAULT_NEAR;
        int capacity = request.capacity();
        ThreadLocalRandom random = ThreadLocalRandom.current();
        // DB clock: last_seen_at and the riders:last_seen score are the same instant.
        long nowMillis = riders.dbNowMillis();
        Instant lastSeen = Instant.ofEpochMilli(nowMillis);

        List<User> newUsers = new ArrayList<>();
        List<Restaurant> newRestaurants = new ArrayList<>();
        List<Rider> newRiders = new ArrayList<>();
        Map<String, Point> riderPositions = new LinkedHashMap<>();
        List<UUID> customerIds = new ArrayList<>();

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
            riderPositions.put(id.toString(), new Point(p[1], p[0]));
        }
        for (int i = 1; i <= request.customerCount(); i++) {
            UUID id = UUID.randomUUID();
            newUsers.add(new User(id, Role.CUSTOMER, "Eval Customer " + i));
            customerIds.add(id);
        }

        // Users first (riders / restaurants reference them); the entities have no associations, so
        // Hibernate cannot order the batches by itself.
        users.saveAll(newUsers);
        users.flush();
        restaurants.saveAll(newRestaurants);
        riders.saveAll(newRiders);

        // The hot index only after commit: dispatch must never see a rider whose row is not committed.
        if (!riderPositions.isEmpty()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    indexRiders(riderPositions, nowMillis);
                }
            });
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

    private void indexRiders(Map<String, Point> positions, long lastSeenMillis) {
        redis.opsForGeo().add(RedisKeys.RIDERS_GEO, positions);
        Set<TypedTuple<String>> lastSeen = new HashSet<>();
        positions.keySet().forEach(id -> lastSeen.add(new DefaultTypedTuple<>(id, (double) lastSeenMillis)));
        redis.opsForZSet().add(RedisKeys.RIDERS_LAST_SEEN, lastSeen);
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

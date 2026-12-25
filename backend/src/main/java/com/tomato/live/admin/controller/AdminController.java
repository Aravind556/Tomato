package com.tomato.live.admin.controller;

import com.tomato.live.admin.dto.AdminDtos;
import com.tomato.live.admin.repository.AdminRepository;
import com.tomato.live.common.redis.RedisCircuitBreaker;
import com.tomato.live.dispatch.service.DispatchMetrics;
import com.tomato.live.dispatch.service.SurgeService;
import com.tomato.live.riders.service.RiderPresenceService;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.data.domain.Limit;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Admin-only read views. The URL rule in SecurityConfig also requires ADMIN for /api/admin/**.
 * Read-only with no business logic, so it calls the repository / pool MXBean directly (CLAUDE.md §4: no
 * pass-through layers).
 */
@RestController
@RequestMapping("/api/admin")
@PreAuthorize("hasRole('ADMIN')")
@Tag(name = "Admin")
public class AdminController {

    static final int MAX_RIDERS = 5_000;

    private final AdminRepository repository;
    private final HikariDataSource hikari; // null when the DataSource is not Hikari
    private final RedisCircuitBreaker redisBreaker;
    private final RiderPresenceService presence;
    private final DispatchMetrics dispatchMetrics;
    private final SurgeService surge;

    public AdminController(AdminRepository repository, DataSource dataSource, RedisCircuitBreaker redisBreaker,
                           RiderPresenceService presence, DispatchMetrics dispatchMetrics,
                           SurgeService surge) {
        this.repository = repository;
        this.hikari = unwrapHikari(dataSource);
        this.redisBreaker = redisBreaker;
        this.presence = presence;
        this.dispatchMetrics = dispatchMetrics;
        this.surge = surge;
    }

    @GetMapping("/riders")
    @Operation(summary = "All riders with capacity, load, pending offers and presence")
    public AdminDtos.RidersResponse riders() {
        return new AdminDtos.RidersResponse(repository.findAllByOrderByCreatedAtAscIdAsc(Limit.of(MAX_RIDERS))
                .stream()
                .map(r -> new AdminDtos.RiderView(r.getId(), r.getCapacity(), r.getActiveLoad(),
                        r.getPendingOffers(), r.isOnline(), r.getLastSeenAt()))
                .toList());
    }

    @GetMapping("/invariants")
    @Operation(summary = "Safety invariants; both counts must always be 0")
    public AdminDtos.InvariantsResponse invariants() {
        AdminRepository.InvariantCounts counts = repository.countInvariantViolations();
        return new AdminDtos.InvariantsResponse(counts.getDoubleAssignedOrders(), counts.getRidersOverCapacity());
    }

    @GetMapping("/surge")
    @Operation(summary = "Hot surge cells: waiting orders, available riders, ratio and delivery-fee multiplier")
    public AdminDtos.SurgeResponse surge() {
        return new AdminDtos.SurgeResponse(surge.enabled(), surge.computedAt(), surge.hotCells().stream()
                .map(h -> new AdminDtos.SurgeCell(h.cell().geohash(), h.cell().center().lat(), h.cell().center().lng(),
                        h.waitingOrders(), h.availableRiders(), h.ratio(), h.multiplier()))
                .toList());
    }

    @GetMapping("/metrics")
    @Operation(summary = "Runtime metrics: DB connection pool, Redis circuit breaker, rider presence, dispatch",
            description = "In-memory counters of this instance only; never touches Postgres or Redis, so it answers "
                    + "during a pool exhaustion or a Redis outage.")
    public AdminDtos.MetricsResponse metrics() {
        return new AdminDtos.MetricsResponse(dbPool(), redisBreaker(), riderPresence(), dispatch());
    }

    private AdminDtos.DispatchMetrics dispatch() {
        DispatchMetrics.Snapshot d = dispatchMetrics.snapshot();
        return new AdminDtos.DispatchMetrics(d.queueLength(), d.pendingEntries(), d.delayedSize(), d.queueSampledAt(),
                d.jobsHandled(), d.jobsObsolete(), d.jobFailures(), d.jobsClaimed(), d.offersMade(),
                d.offersAccepted(), d.offersDeclined(), d.offersExpired(), d.offersCancelled(), d.lateAccepts(),
                d.unpingedFallbacks(), d.retriesScheduled(), d.retriesMoved(), d.reconciledJobs(),
                d.jobsDeadLettered(), d.riderOrdersRepaired());
    }

    private AdminDtos.RedisBreakerMetrics redisBreaker() {
        RedisCircuitBreaker.Snapshot s = redisBreaker.snapshot();
        return new AdminDtos.RedisBreakerMetrics(s.state().name(), s.consecutiveFailures(), s.opens(), s.probes(),
                s.failures(), s.shedByOperation().getOrDefault("ping", 0L), s.shed(),
                redisBreaker.inRecoveryGrace(presence.offlineWindow()));
    }

    private AdminDtos.RiderPresenceMetrics riderPresence() {
        RiderPresenceService.Metrics m = presence.metrics();
        return new AdminDtos.RiderPresenceMetrics(m.cameOnlineFlushed(), m.cameOnlineUpdates(),
                m.cameOnlineFlushFailures(), m.sweptOffline(), m.riderWentOfflineEvents(), m.reconcileFixes());
    }

    private AdminDtos.DbPool dbPool() {
        if (hikari == null) {
            return new AdminDtos.DbPool(0, 0, 0, 0, 0);
        }
        HikariPoolMXBean pool = hikari.getHikariPoolMXBean(); // null until the pool has started
        if (pool == null) {
            return new AdminDtos.DbPool(0, 0, 0, 0, hikari.getMaximumPoolSize());
        }
        return new AdminDtos.DbPool(pool.getActiveConnections(), pool.getIdleConnections(),
                pool.getThreadsAwaitingConnection(), pool.getTotalConnections(), hikari.getMaximumPoolSize());
    }

    private static HikariDataSource unwrapHikari(DataSource dataSource) {
        try {
            return dataSource.isWrapperFor(HikariDataSource.class) ? dataSource.unwrap(HikariDataSource.class) : null;
        } catch (SQLException e) {
            return null;
        }
    }
}

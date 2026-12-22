package com.tomato.live.admin.controller;

import com.tomato.live.admin.dto.AdminDtos;
import com.tomato.live.admin.repository.AdminRepository;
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

    public AdminController(AdminRepository repository, DataSource dataSource) {
        this.repository = repository;
        this.hikari = unwrapHikari(dataSource);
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

    @GetMapping("/metrics")
    @Operation(summary = "Runtime metrics: DB connection pool (active, idle, pending, total, max)")
    public AdminDtos.MetricsResponse metrics() {
        return new AdminDtos.MetricsResponse(dbPool());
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

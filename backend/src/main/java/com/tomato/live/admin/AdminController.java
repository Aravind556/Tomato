package com.tomato.live.admin;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.data.domain.Limit;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Admin-only read views. The URL rule in SecurityConfig also requires ADMIN for /api/admin/**.
 * Read-only with no logic, so it calls the repository directly (CLAUDE.md §4: no pass-through layers).
 */
@RestController
@RequestMapping("/api/admin")
@PreAuthorize("hasRole('ADMIN')")
@Tag(name = "Admin")
public class AdminController {

    static final int MAX_RIDERS = 5_000;

    private final AdminRepository repository;

    public AdminController(AdminRepository repository) {
        this.repository = repository;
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
}

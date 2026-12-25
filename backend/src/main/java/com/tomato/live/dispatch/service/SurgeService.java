package com.tomato.live.dispatch.service;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.geo.Geo;
import com.tomato.live.common.geo.GeoCell;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.orders.repository.OrderRepository.WaitingOrders;
import com.tomato.live.riders.repository.LocationStore;
import com.tomato.live.riders.repository.RiderRepository;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Surge per geohash-6 cell (PRD §3.9): READY orders with no rider and no offer out, divided by available riders
 * (online, free slot), both counted over the cell and its neighbours, because one cell (about 1 km) is much smaller than a rider's reach.
 * {@link SurgeMonitor} recomputes the hot cells; order creation and dispatch only read the result from memory, so they
 * need no extra Redis or database call. Every instance derives it from the same Postgres and Redis data.
 */
@Service
public class SurgeService {

    private static final Logger log = LoggerFactory.getLogger(SurgeService.class);

    public static final BigDecimal NONE = new BigDecimal("1.00");
    /** The multiplier just above the threshold; it then grows linearly to the maximum. */
    static final double FIRST_STEP = 1.10;
    /** A result older than this many intervals is ignored (the refresh keeps failing). */
    private static final int MAX_AGE_INTERVALS = 3;

    /** One hot cell. The counts cover the cell and its neighbours; {@code ratio} = orders / max(1, riders). */
    public record HotCell(GeoCell cell, int waitingOrders, int availableRiders, double ratio, BigDecimal multiplier) {
    }

    /** The hot cells at {@code computedAt}; {@code nanos} is {@link System#nanoTime} then (for the age check). */
    private record Snapshot(Map<GeoCell, HotCell> cells, Instant computedAt, long nanos) {
    }

    private final OrderRepository orders;
    private final RiderRepository riders;
    private final LocationStore locations;
    private final AppProperties.Surge config;

    private volatile Snapshot snapshot; // null before the first refresh

    public SurgeService(OrderRepository orders, RiderRepository riders, LocationStore locations,
                        AppProperties properties) {
        this.orders = orders;
        this.riders = riders;
        this.locations = locations;
        this.config = properties.surge();
    }

    /** The delivery-fee multiplier for a pickup at this position; 1.00 when it is not in a hot cell. */
    public BigDecimal multiplierAt(double lat, double lng) {
        HotCell hot = current().get(GeoCell.of(lat, lng));
        return hot == null ? NONE : hot.multiplier();
    }

    public boolean isHot(double lat, double lng) {
        return current().containsKey(GeoCell.of(lat, lng));
    }

    /** Hot cells, highest ratio first. */
    public List<HotCell> hotCells() {
        return current().values().stream()
                .sorted(Comparator.comparingDouble(HotCell::ratio).reversed().thenComparing(h -> h.cell().geohash()))
                .toList();
    }

    public boolean enabled() {
        return config.enabled();
    }

    /** When the hot cells were last computed; null before the first time. */
    public Instant computedAt() {
        Snapshot s = snapshot;
        return s == null ? null : s.computedAt();
    }

    private Map<GeoCell, HotCell> current() {
        Snapshot s = snapshot;
        if (!config.enabled() || s == null
                || System.nanoTime() - s.nanos() > MAX_AGE_INTERVALS * config.interval().toNanos()) {
            return Map.of();
        }
        return s.cells();
    }

    /** Recomputes the hot cells. Throws when Postgres or Redis is unavailable; the previous result then stays. */
    public void refresh() {
        List<WaitingOrders> waiting = orders.countWaitingByRestaurant();
        long total = waiting.stream().mapToLong(WaitingOrders::getOrders).sum();
        // the riders are only needed when some cell can be hot at all
        List<Geo.Point> free = total < config.minOrders() ? List.of() : locations.positions(riders.findFreeIds());
        Map<GeoCell, HotCell> hot = compute(waiting, free, config);
        Snapshot previous = snapshot;
        snapshot = new Snapshot(hot, Instant.now(), System.nanoTime());
        if (!hot.isEmpty() || (previous != null && !previous.cells().isEmpty())) {
            log.info("event=surge_refreshed hot_cells={} waiting_orders={} available_riders={}", hot.size(), total,
                    free.size());
        }
    }

    static Map<GeoCell, HotCell> compute(List<? extends WaitingOrders> waiting, List<Geo.Point> freeRiders,
                                         AppProperties.Surge config) {
        Map<GeoCell, Integer> demand = new HashMap<>();
        waiting.forEach(w -> demand.merge(GeoCell.of(w.getLat(), w.getLng()), Math.toIntExact(w.getOrders()),
                Integer::sum));
        Map<GeoCell, Integer> supply = new HashMap<>();
        freeRiders.forEach(p -> supply.merge(GeoCell.of(p.lat(), p.lng()), 1, Integer::sum));

        // only a cell with demand in its area can be hot
        Set<GeoCell> candidates = new LinkedHashSet<>();
        demand.keySet().forEach(c -> candidates.addAll(c.area()));
        Map<GeoCell, HotCell> hot = new HashMap<>();
        for (GeoCell cell : candidates) {
            int orders = sum(demand, cell);
            if (orders < config.minOrders()) {
                continue;
            }
            int riders = sum(supply, cell);
            double ratio = (double) orders / Math.max(1, riders);
            if (ratio > config.threshold()) {
                hot.put(cell, new HotCell(cell, orders, riders, ratio, multiplier(ratio, config)));
            }
        }
        return Map.copyOf(hot);
    }

    private static int sum(Map<GeoCell, Integer> counts, GeoCell cell) {
        return cell.area().stream().mapToInt(c -> counts.getOrDefault(c, 0)).sum();
    }

    /** 1.00 up to the threshold, then from 1.10 linearly to {@code max-multiplier} at {@code full-ratio}. */
    static BigDecimal multiplier(double ratio, AppProperties.Surge config) {
        if (ratio <= config.threshold()) {
            return NONE;
        }
        double progress = Math.min(1, (ratio - config.threshold()) / (config.fullRatio() - config.threshold()));
        return BigDecimal.valueOf(FIRST_STEP + progress * (config.maxMultiplier() - FIRST_STEP))
                .setScale(2, RoundingMode.HALF_UP);
    }
}

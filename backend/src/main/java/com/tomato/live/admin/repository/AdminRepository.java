package com.tomato.live.admin.repository;

import com.tomato.live.riders.entity.Rider;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

/** Read-only admin queries (no CRUD, so it extends the plain {@link Repository} marker). */
public interface AdminRepository extends Repository<Rider, UUID> {

    /** Both counts must always be 0 (column aliases are quoted so they map to the projection getters). */
    interface InvariantCounts {
        long getDoubleAssignedOrders();

        long getRidersOverCapacity();
    }

    List<Rider> findAllByOrderByCreatedAtAscIdAsc(Limit limit);

    /**
     * One statement, so both counts come from one consistent snapshot.
     * <ul>
     *   <li>double-assigned orders: more than one ACCEPTED offer, or an ACCEPTED offer whose rider differs
     *       from {@code orders.rider_id};</li>
     *   <li>riders over capacity: counters over capacity or negative, or more live orders (READY /
     *       PICKED_UP with their rider_id) than capacity.</li>
     * </ul>
     */
    @Query(value = """
            SELECT
              (SELECT count(*) FROM (
                   SELECT order_id FROM offers WHERE status = 'ACCEPTED'
                   GROUP BY order_id HAVING count(*) > 1
                   UNION
                   SELECT o.id FROM orders o
                   JOIN offers f ON f.order_id = o.id AND f.status = 'ACCEPTED'
                   WHERE o.rider_id IS NOT NULL AND o.rider_id <> f.rider_id
               ) bad) AS "doubleAssignedOrders",
              (SELECT count(*) FROM riders r
               WHERE r.active_load + r.pending_offers > r.capacity
                  OR r.active_load < 0 OR r.pending_offers < 0
                  OR (SELECT count(*) FROM orders o
                      WHERE o.rider_id = r.id AND o.status IN ('READY', 'PICKED_UP')) > r.capacity
              ) AS "ridersOverCapacity"
            """, nativeQuery = true)
    InvariantCounts countInvariantViolations();
}

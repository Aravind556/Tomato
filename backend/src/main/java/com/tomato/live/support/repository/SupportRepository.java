package com.tomato.live.support.repository;

import com.tomato.live.events.entity.OrderEvent;
import com.tomato.live.orders.entity.Order;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

/** Read-only queries of AI support and the delay views. */
public interface SupportRepository extends Repository<Order, UUID> {

    /** The DB clock: every "late by" and "waiting since" is measured on it, never on the JVM clock. */
    @Query(value = "SELECT CAST(FLOOR(EXTRACT(EPOCH FROM clock_timestamp()) * 1000) AS bigint)", nativeQuery = true)
    long databaseNowMs();

    /**
     * Unfinished orders, earliest promise first. An order still unpaid at its promised time was abandoned: nothing ends
     * such orders, and they would fill the list before the live ones.
     */
    @Query("""
            SELECT o FROM Order o
             WHERE o.status IN (com.tomato.live.orders.entity.OrderStatus.PLACED,
                                com.tomato.live.orders.entity.OrderStatus.ACCEPTED,
                                com.tomato.live.orders.entity.OrderStatus.READY,
                                com.tomato.live.orders.entity.OrderStatus.PICKED_UP)
               AND (o.paymentStatus = com.tomato.live.orders.entity.PaymentStatus.PAID OR o.promisedAt > :now)
             ORDER BY o.promisedAt ASC NULLS LAST, o.id""")
    List<Order> findUnfinished(Instant now, Limit limit);

    /** The logs of several orders in one query, in write order. */
    @Query("SELECT e FROM OrderEvent e WHERE e.orderId IN :orderIds ORDER BY e.seq")
    List<OrderEvent> findEvents(Collection<UUID> orderIds);
}

package com.tomato.live.payments.repository;

import com.tomato.live.payments.entity.PaymentEvent;
import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

/** {@code payment_events}: the webhook dedupe table (PK {@code event_id}). */
public interface PaymentEventRepository extends JpaRepository<PaymentEvent, String> {

    /**
     * Claims the event id. Returns 1 for the first delivery and 0 for a repeat (a concurrent second
     * insert waits for the first transaction, then does nothing).
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            INSERT INTO payment_events (event_id, order_id, type, amount, signature_ts, outcome)
            VALUES (:eventId, :orderId, :type, :amount, :signatureTs, :outcome)
            ON CONFLICT (event_id) DO NOTHING
            """, nativeQuery = true)
    int insertIfAbsent(String eventId, UUID orderId, String type, BigDecimal amount, long signatureTs,
                       String outcome);
}

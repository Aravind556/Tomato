package com.tomato.live.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.service.OrderStatusChanged;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * {@link OrderStatusChanged} is published inside the status-change transaction (so steps 5/6 can
 * consume it with {@code AFTER_COMMIT}) and never for a refused transition. Own context: workers off.
 */
@Import(OrderStatusEventIT.Recorder.class)
@TestPropertySource(properties = "app.workers.enabled=false")
class OrderStatusEventIT extends OrdersITBase {

    static class Recorder {
        final List<OrderStatusChanged> published = new CopyOnWriteArrayList<>();
        final List<Boolean> publishedInTransaction = new CopyOnWriteArrayList<>();
        final List<OrderStatusChanged> afterCommit = new CopyOnWriteArrayList<>();

        @EventListener
        void onPublish(OrderStatusChanged event) {
            published.add(event);
            publishedInTransaction.add(TransactionSynchronizationManager.isActualTransactionActive());
        }

        @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
        void onCommit(OrderStatusChanged event) {
            afterCommit.add(event);
        }

        List<OrderStatusChanged> committedFor(UUID orderId) {
            return afterCommit.stream().filter(e -> e.orderId().equals(orderId)).toList();
        }

        List<OrderStatusChanged> publishedFor(UUID orderId) {
            return published.stream().filter(e -> e.orderId().equals(orderId)).toList();
        }
    }

    @Autowired
    Recorder recorder;

    @Test
    void eachSuccessfulChangePublishesOneEventInsideTheTransaction() {
        Actors a = actors();
        UUID id = placeOrder(a);
        markPaid(id);
        assertThat(setStatus(id, a.restaurantToken(), "ACCEPTED").status()).isEqualTo(200);
        assertThat(setStatus(id, a.restaurantToken(), "READY").status()).isEqualTo(200);

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(recorder.committedFor(id)).containsExactly(
                new OrderStatusChanged(id, OrderStatus.PLACED, OrderStatus.ACCEPTED),
                new OrderStatusChanged(id, OrderStatus.ACCEPTED, OrderStatus.READY)));
        assertThat(recorder.publishedInTransaction).doesNotContain(false);
    }

    @Test
    void refusedTransitionsPublishNothing() {
        Actors a = actors();
        UUID id = placeOrder(a);
        assertThat(setStatus(id, a.restaurantToken(), "ACCEPTED").status()).isEqualTo(409);   // unpaid
        assertThat(setStatus(id, a.customerToken(), "ACCEPTED").status()).isEqualTo(403);     // wrong actor
        assertThat(setStatus(id, a.restaurantToken(), "DELIVERED").status()).isEqualTo(409);  // illegal
        assertThat(recorder.publishedFor(id)).isEmpty();
        assertThat(recorder.committedFor(id)).isEmpty();
    }
}

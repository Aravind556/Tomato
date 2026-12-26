package com.tomato.live.support.service;

import static com.tomato.live.support.service.DelayReason.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.riders.repository.LocationStore.TrailPoint;
import com.tomato.live.support.service.DelayClassifier.Finding;
import com.tomato.live.support.service.DelayClassifier.History;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** One test per delay rule. Times are minutes after the order was placed. */
class DelayClassifierTest {

    private static final Instant T0 = Instant.parse("2026-01-01T12:00:00Z");

    private final DelayClassifier classifier = new DelayClassifier(properties());

    private static AppProperties properties() {
        AppProperties p = mock(AppProperties.class);
        when(p.support()).thenReturn(new AppProperties.Support(Duration.ofMinutes(5), Duration.ofMinutes(5),
                Duration.ofMinutes(2), 2, 3_000, 5_000, Duration.ofMinutes(3), 50, 200, null));
        return p;
    }

    /** A smooth order; each test changes what it is about. */
    private static final class Order {
        OrderStatus status = OrderStatus.PICKED_UP;
        boolean paid = true;
        Integer paidAt = 1;
        Integer acceptedAt = 3;
        Integer readyAt = 15;
        Integer assignedAt = 16;
        int now = 25;
        int expired;
        boolean noRider;
        boolean offline;
        boolean stalled;
        Long pickupM = 800L;
        double tripM = 2_500;
        String surge = "1.00";

        private static Instant at(Integer minute) {
            return minute == null ? null : T0.plus(Duration.ofMinutes(minute));
        }

        History history() {
            return new History(status, paid, at(now), T0, at(paidAt), at(acceptedAt), at(readyAt), at(assignedAt), 15,
                    expired, noRider, offline, stalled, pickupM, tripM, new BigDecimal(surge));
        }
    }

    private List<DelayReason> codes(Order o) {
        return classifier.classify(o.history()).stream().map(Finding::code).toList();
    }

    @Test
    void aSmoothOrderHasNoReason() {
        assertThat(codes(new Order())).isEmpty();
    }

    @Test
    void anUnpaidOrderWaitsForItsPayment() {
        Order o = new Order();
        o.status = OrderStatus.PLACED;
        o.paid = false;
        o.paidAt = o.acceptedAt = o.readyAt = o.assignedAt = null;
        o.now = 1;
        assertThat(codes(o)).containsExactly(PAYMENT_PENDING);
    }

    @Test
    void aLatePaymentIsAReasonButNotTheRestaurantsFault() {
        Order o = new Order();
        o.paidAt = 9;
        o.acceptedAt = 10;
        o.readyAt = 20;
        o.assignedAt = 21;
        assertThat(classifier.classify(o.history())).singleElement().satisfies(f -> {
            assertThat(f.code()).isEqualTo(PAYMENT_PENDING);
            assertThat(f.minutes()).isEqualTo(9);
        });
    }

    @Test
    void theRestaurantMustConfirmWithinFiveMinutesOfThePayment() {
        Order o = new Order();
        o.status = OrderStatus.PLACED;
        o.acceptedAt = o.readyAt = o.assignedAt = null;
        o.now = 6; // exactly 5 min after the payment
        assertThat(codes(o)).isEmpty();
        o.now = 7;
        assertThat(codes(o)).containsExactly(RESTAURANT_SLOW_ACCEPT);
    }

    @Test
    void cookingLongerThanPromisedIsAnOverrun() {
        Order o = new Order();
        o.status = OrderStatus.ACCEPTED;
        o.readyAt = o.assignedAt = null;
        o.now = 18; // 15 min after ACCEPTED, as promised
        assertThat(codes(o)).isEmpty();
        o.now = 22;
        assertThat(classifier.classify(o.history())).singleElement()
                .isEqualTo(new Finding(PREP_OVERRUN, 4L, "the kitchen needed 4 min more than planned"));
    }

    @Test
    void noRiderCountsAtOnceWhileSearchingAndLaterOnlyIfItTookLong() {
        Order o = new Order();
        o.noRider = true;
        assertThat(codes(o)).as("found after 1 min").isEmpty();
        o.assignedAt = 19;
        assertThat(codes(o)).containsExactly(NO_RIDER_AVAILABLE);

        o.status = OrderStatus.READY;
        o.assignedAt = null;
        o.now = 15;
        assertThat(codes(o)).as("still searching").containsExactly(NO_RIDER_AVAILABLE);
    }

    @Test
    void twoUnansweredOffersAreAReasonOneIsNot() {
        Order o = new Order();
        o.expired = 1;
        assertThat(codes(o)).isEmpty();
        o.expired = 2;
        assertThat(codes(o)).containsExactly(OFFER_TIMEOUTS);
    }

    @Test
    void riderDistanceAndDemandRules() {
        Order o = new Order();
        o.pickupM = 3_001L;
        o.stalled = true;
        o.offline = true;
        o.surge = "1.20";
        o.tripM = 5_001;
        assertThat(codes(o)).as("minutes first, then phase order").containsExactly(RIDER_STALLED,
                RIDER_FAR_FROM_PICKUP, RIDER_OFFLINE, HIGH_DEMAND_SURGE, LONG_DISTANCE);
    }

    @Test
    void theReasonThatCostTheMostTimeComesFirst() {
        Order o = new Order();
        o.acceptedAt = 8;   // 7 min to confirm
        o.readyAt = 40;     // 17 min over
        o.assignedAt = 41;
        o.now = 45;
        assertThat(codes(o)).containsExactly(PREP_OVERRUN, RESTAURANT_SLOW_ACCEPT);
    }

    // ---------------------------------------------------------------- stalled

    /** A point every 5 s for {@code seconds}, ending at {@code nowMs}; {@code stepDeg} of latitude per point. */
    private static List<TrailPoint> trail(long nowMs, int seconds, double stepDeg) {
        List<TrailPoint> points = new ArrayList<>();
        for (int s = seconds; s >= 0; s -= 5) {
            points.add(new TrailPoint(12.97 + stepDeg * (seconds - s) / 5, 77.59, nowMs - s * 1000L));
        }
        return points;
    }

    @Test
    void aRiderIsStalledOnlyAfterStandingStillForTheWholeTime() {
        long now = T0.toEpochMilli();
        assertThat(classifier.stalled(trail(now, 200, 0), now)).isTrue();
        assertThat(classifier.stalled(trail(now, 200, 0.0002), now)).as("22 m per ping").isFalse();
        assertThat(classifier.stalled(trail(now, 100, 0), now)).as("not watched long enough").isFalse();
        assertThat(classifier.stalled(trail(now - 120_000, 200, 0), now)).as("silent, not stalled").isFalse();
        assertThat(classifier.stalled(List.of(), now)).isFalse();
    }
}

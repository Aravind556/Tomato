package com.tomato.live.dispatch.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.tomato.live.common.db.TestDbRetry;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.common.security.AuthUser;
import com.tomato.live.common.security.Role;
import com.tomato.live.common.web.ApiHeaders;
import com.tomato.live.dispatch.dto.OfferDtos.AssignmentView;
import com.tomato.live.dispatch.dto.OfferDtos.Point;
import com.tomato.live.dispatch.entity.OfferStatus;
import com.tomato.live.dispatch.service.OfferService;
import com.tomato.live.orders.entity.OrderStatus;
import java.sql.SQLTransientConnectionException;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.hibernate.exception.JDBCConnectionException;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * CONTEXT.md §5 / D14: offer accept is a critical write, retried from OUTSIDE the transaction on pool exhaustion
 * ({@code DbRetry.critical("offer_accept")}); a business 409 is never retried; a replay keeps its header after a
 * retry. Real controller + real {@code DbRetry} (1-2 ms backoff) + a mocked {@link OfferService}.
 */
class OfferControllerRetryTest {

    private static final int MAX_ATTEMPTS = 5;

    private final UUID riderId = UUID.randomUUID();
    private final UUID offerId = UUID.randomUUID();
    private final AuthUser rider = new AuthUser(riderId, Role.RIDER);
    private final AssignmentView view = new AssignmentView(offerId, UUID.randomUUID(), riderId, OfferStatus.ACCEPTED,
            OrderStatus.READY, Instant.now(), Instant.now(), new Point(1, 2), new Point(3, 4), 500, false, null);
    private final OfferService service = mock(OfferService.class);
    private final OfferController controller = new OfferController(service, TestDbRetry.fast(MAX_ATTEMPTS));

    private static RuntimeException poolTimeout() {
        return new CannotCreateTransactionException("Could not open JPA EntityManager for transaction",
                new JDBCConnectionException("Unable to acquire JDBC Connection",
                        new SQLTransientConnectionException("HikariPool-1 - Connection is not available")));
    }

    @Test
    void acceptRetriesPoolTimeoutsAndAnswersTheOneAssignment() {
        when(service.accept(any(), any(), any())).thenThrow(poolTimeout(), poolTimeout())
                .thenReturn(new OfferService.AcceptResult(view, false));

        ResponseEntity<AssignmentView> res = controller.accept(rider, riderId, offerId);

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getBody()).isSameAs(view);
        assertThat(res.getHeaders().containsHeader(ApiHeaders.IDEMPOTENT_REPLAYED)).isFalse();
        verify(service, times(3)).accept(rider, riderId, offerId);
    }

    @Test
    void anAcceptThatTurnsOutToBeAReplayAfterARetryCarriesTheReplayHeader() {
        when(service.accept(any(), any(), any())).thenThrow(poolTimeout())
                .thenReturn(new OfferService.AcceptResult(view, true));

        ResponseEntity<AssignmentView> res = controller.accept(rider, riderId, offerId);

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst(ApiHeaders.IDEMPOTENT_REPLAYED)).isEqualTo("true");
        verify(service, times(2)).accept(rider, riderId, offerId);
    }

    @Test
    void aBusinessConflictIsNeverRetried() {
        ApiException late = new ApiException(ErrorCode.OFFER_EXPIRED, "late", Map.of());
        when(service.accept(any(), any(), any())).thenThrow(late);

        assertThatThrownBy(() -> controller.accept(rider, riderId, offerId)).isSameAs(late);

        verify(service, times(1)).accept(rider, riderId, offerId);
    }

    @Test
    void acceptGivesUpAfterMaxAttemptsWithTheTimeoutForThe503Mapping() {
        RuntimeException last = poolTimeout();
        when(service.accept(any(), any(), any())).thenThrow(poolTimeout(), poolTimeout(), poolTimeout(),
                poolTimeout(), last);

        assertThatThrownBy(() -> controller.accept(rider, riderId, offerId)).isSameAs(last);

        verify(service, times(MAX_ATTEMPTS)).accept(rider, riderId, offerId);
    }
}

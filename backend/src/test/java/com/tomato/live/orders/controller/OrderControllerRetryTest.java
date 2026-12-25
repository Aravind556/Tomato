package com.tomato.live.orders.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.tomato.live.common.db.TestDbRetry;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.common.security.AuthUser;
import com.tomato.live.common.security.Role;
import com.tomato.live.common.web.ApiHeaders;
import com.tomato.live.orders.dto.OrderDtos.CreateOrderRequest;
import com.tomato.live.orders.dto.OrderDtos.OrderView;
import com.tomato.live.orders.dto.OrderDtos.StatusChangeRequest;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.entity.PaymentStatus;
import com.tomato.live.orders.service.OrderService;
import com.tomato.live.tracking.service.TrackingService;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.hibernate.exception.JDBCConnectionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * CONTEXT.md D14 at the controller: {@code POST /api/orders} and {@code POST /api/orders/{id}/status} are
 * critical writes wrapped in {@code DbRetry.critical} from OUTSIDE the service transaction; a pool-acquisition
 * timeout is retried and the caller sees the single successful result, any other exception propagates after
 * one call, and reads are never retried. Plain unit test: real controller + real {@code DbRetry} (1-2 ms
 * backoff) + a scripted {@link OrderService} stub, no Spring context. The DB-level "exactly one order" proof
 * through a really exhausted pool is {@code OrderPoolExhaustionIT}.
 */
class OrderControllerRetryTest {

    private static final int MAX_ATTEMPTS = 5;

    private final AuthUser customer = new AuthUser(UUID.randomUUID(), Role.CUSTOMER);
    private final UUID orderId = UUID.randomUUID();
    private final OrderView view = view(orderId, OrderStatus.PLACED);
    private final CreateOrderRequest body = new CreateOrderRequest(UUID.randomUUID(), List.of(), null);

    private ScriptedOrderService service;
    private OrderController controller;

    /** What a {@code @Transactional} call throws when Hikari times out: Spring → Hibernate → Hikari. */
    private static RuntimeException poolTimeout() {
        return new CannotCreateTransactionException("Could not open JPA EntityManager for transaction",
                new JDBCConnectionException("Unable to acquire JDBC Connection",
                        new SQLTransientConnectionException("HikariPool-1 - Connection is not available")));
    }

    @BeforeEach
    void setUp() {
        service = new ScriptedOrderService();
        controller = new OrderController(service, TestDbRetry.fast(MAX_ATTEMPTS),
                mock(TrackingService.class));
        // create() builds the Location header from the current request
        RequestContextHolder.setRequestAttributes(
                new ServletRequestAttributes(new MockHttpServletRequest("POST", "/api/orders")));
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    // ------------------------------------------------------------------ create

    @Test
    void createRetriesPoolTimeoutsAndReturnsTheOneCreatedOrderAs201() {
        service.script(poolTimeout(), poolTimeout(), new OrderService.CreateResult(view, false));

        ResponseEntity<OrderView> res = controller.create(customer, "key-1", body);

        assertThat(res.getStatusCode().value()).isEqualTo(201);
        assertThat(res.getBody()).isSameAs(view);
        assertThat(res.getHeaders().getFirst(HttpHeaders.LOCATION)).endsWith("/api/orders/" + orderId);
        assertThat(res.getHeaders().containsHeader(ApiHeaders.IDEMPOTENT_REPLAYED)).isFalse();
        // three fresh calls of the @Transactional method, each with exactly the caller's input
        assertThat(service.calls).hasValue(3);
        assertThat(service.createArgs).hasSize(3).allSatisfy(args -> {
            assertThat(args[0]).isSameAs(customer);
            assertThat(args[1]).isEqualTo("key-1");
            assertThat(args[2]).isSameAs(body);
        });
    }

    @Test
    void createThatTurnsOutToBeAReplayAfterARetryIs200WithTheReplayHeader() {
        // e.g. the client's own retry won while this request was waiting for a connection
        service.script(poolTimeout(), new OrderService.CreateResult(view, true));

        ResponseEntity<OrderView> res = controller.create(customer, "key-1", body);

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst(ApiHeaders.IDEMPOTENT_REPLAYED)).isEqualTo("true");
        assertThat(res.getHeaders().containsHeader(HttpHeaders.LOCATION)).isFalse();
        assertThat(res.getBody()).isSameAs(view);
        assertThat(service.calls).hasValue(2);
    }

    @Test
    void createGivesUpAfterMaxAttemptsAndRethrowsTheTimeoutForThe503Mapping() {
        RuntimeException[] timeouts = new RuntimeException[MAX_ATTEMPTS];
        for (int i = 0; i < MAX_ATTEMPTS; i++) {
            timeouts[i] = poolTimeout();
        }
        service.script((Object[]) timeouts);

        assertThatThrownBy(() -> controller.create(customer, "key-1", body)).isSameAs(timeouts[MAX_ATTEMPTS - 1]);

        assertThat(service.calls).hasValue(MAX_ATTEMPTS);
    }

    @Test
    void createDoesNotRetryAnythingThatIsNotAPoolTimeout() {
        for (RuntimeException other : nonTimeouts()) {
            setUp();
            service.script(other, new OrderService.CreateResult(view, false));

            assertThatThrownBy(() -> controller.create(customer, "key-1", body)).as(other.toString()).isSameAs(other);

            assertThat(service.calls).as(other.toString()).hasValue(1);
        }
    }

    // ------------------------------------------------------------------ status change

    @Test
    void statusChangeRetriesPoolTimeoutsAndReturnsTheChangedOrder() {
        OrderView cancelled = view(orderId, OrderStatus.CANCELLED);
        service.script(poolTimeout(), poolTimeout(), cancelled);

        OrderView res = controller.changeStatus(customer, orderId,
                new StatusChangeRequest(OrderStatus.CANCELLED, "changed my mind"));

        assertThat(res).isSameAs(cancelled);
        assertThat(service.calls).hasValue(3);
        assertThat(service.statusArgs).hasSize(3).allSatisfy(args -> {
            assertThat(args[0]).isSameAs(customer);
            assertThat(args[1]).isEqualTo(orderId);
            assertThat(args[2]).isEqualTo(OrderStatus.CANCELLED);
            assertThat(args[3]).isEqualTo("changed my mind");
        });
    }

    @Test
    void statusChangeDoesNotRetryAnythingThatIsNotAPoolTimeout() {
        for (RuntimeException other : nonTimeouts()) {
            setUp();
            service.script(other, view);

            assertThatThrownBy(() -> controller.changeStatus(customer, orderId,
                    new StatusChangeRequest(OrderStatus.CANCELLED, null))).as(other.toString()).isSameAs(other);

            assertThat(service.calls).as(other.toString()).hasValue(1);
        }
    }

    @Test
    void statusChangeGivesUpAfterMaxAttempts() {
        Object[] timeouts = new Object[MAX_ATTEMPTS + 1];
        for (int i = 0; i < MAX_ATTEMPTS; i++) {
            timeouts[i] = poolTimeout();
        }
        timeouts[MAX_ATTEMPTS] = view; // never reached
        service.script(timeouts);

        assertThatThrownBy(() -> controller.changeStatus(customer, orderId,
                new StatusChangeRequest(OrderStatus.CANCELLED, null))).isSameAs(timeouts[MAX_ATTEMPTS - 1]);

        assertThat(service.calls).hasValue(MAX_ATTEMPTS);
    }

    // ------------------------------------------------------------------ reads

    @Test
    void readsAreNeverRetriedAPoolTimeoutPropagatesAfterOneCall() {
        RuntimeException timeout = poolTimeout();
        service.script(timeout, view);

        assertThatThrownBy(() -> controller.get(customer, orderId)).isSameAs(timeout);

        assertThat(service.calls).hasValue(1);
    }

    // ------------------------------------------------------------------ fixtures

    /** Business errors, constraint violations and connection failures that are not a pool-acquisition timeout. */
    private static List<RuntimeException> nonTimeouts() {
        return List.of(
                new ApiException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "different body", Map.of()),
                new ApiException(ErrorCode.ILLEGAL_TRANSITION, "Cannot move DELIVERED -> CANCELLED", Map.of()),
                new ApiException(ErrorCode.FORBIDDEN, "not yours", Map.of()),
                new DataIntegrityViolationException("duplicate key"),
                new DataAccessResourceFailureException("refused", new SQLException("Connection refused", "08001")),
                new IllegalStateException("boom"));
    }

    private static OrderView view(UUID id, OrderStatus status) {
        return new OrderView(id, status, new BigDecimal("225.00"), PaymentStatus.PENDING, null, null, null,
                List.of(), new BigDecimal("200.00"), new BigDecimal("25.00"), new BigDecimal("1.00"), null, null,
                null, null, false, null, null, null, null, List.of());
    }

    /**
     * Each call takes the next scripted step: a RuntimeException is thrown, anything else is returned. The
     * steps are shared by create / get / changeStatus (each test drives one of them). Collaborators are null:
     * the real methods are never reached.
     */
    static final class ScriptedOrderService extends OrderService {

        final AtomicInteger calls = new AtomicInteger();
        final List<Object[]> createArgs = new ArrayList<>();
        final List<Object[]> statusArgs = new ArrayList<>();
        private final List<Object> steps = new ArrayList<>();

        ScriptedOrderService() {
            super(null, null, null, null, null, null, null, null, null);
        }

        void script(Object... next) {
            steps.clear();
            steps.addAll(List.of(next));
        }

        @Override
        public CreateResult create(AuthUser caller, String idempotencyKey, CreateOrderRequest request) {
            createArgs.add(new Object[] {caller, idempotencyKey, request});
            return (CreateResult) next();
        }

        @Override
        public OrderView get(AuthUser caller, UUID orderId) {
            return (OrderView) next();
        }

        @Override
        public OrderView changeStatus(AuthUser caller, UUID orderId, OrderStatus to, String reason) {
            statusArgs.add(new Object[] {caller, orderId, to, reason});
            return (OrderView) next();
        }

        private Object next() {
            int i = calls.getAndIncrement();
            if (i >= steps.size()) {
                throw new AssertionError("unexpected extra call #" + (i + 1));
            }
            Object step = steps.get(i);
            if (step instanceof RuntimeException ex) {
                throw ex;
            }
            return step;
        }
    }
}

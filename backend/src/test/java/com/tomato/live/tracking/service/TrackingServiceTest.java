package com.tomato.live.tracking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.error.ApiException;
import com.tomato.live.common.error.ErrorCode;
import com.tomato.live.common.redis.RedisUnavailableException;
import com.tomato.live.common.security.AuthUser;
import com.tomato.live.common.security.Role;
import com.tomato.live.orders.dto.OrderDtos.DropoffView;
import com.tomato.live.orders.dto.OrderDtos.OrderView;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.entity.PaymentStatus;
import com.tomato.live.orders.service.OrderService;
import com.tomato.live.restaurants.entity.Restaurant;
import com.tomato.live.restaurants.repository.RestaurantRepository;
import com.tomato.live.riders.repository.LocationStore;
import com.tomato.live.riders.repository.LocationStore.RiderPosition;
import com.tomato.live.riders.service.SpeedModel;
import com.tomato.live.tracking.dto.TrackingDtos.TrackingMessage;
import com.tomato.live.tracking.service.TrackingHubTest.Recorder;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.WebAsyncUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code TrackingService.subscribe} without HTTP or Redis: what a client that connects at an awkward moment sees. The
 * order "changes" between the first read and the registration by letting the mocked {@code OrderService.get} answer
 * differently the second time (the race cannot be timed reliably end to end). The stream is written to a MockMvc
 * response, through the real {@link TrackingHub} and Spring's real SSE writer.
 */
class TrackingServiceTest {

    private static final int MAX_STREAMS = 2;
    private static final Instant PROMISED_AT = Instant.parse("2026-12-23T10:00:00Z");

    private final OrderService orders = mock(OrderService.class);
    private final RestaurantRepository restaurants = mock(RestaurantRepository.class);
    private final LocationStore locations = mock(LocationStore.class);
    private final UUID orderId = UUID.randomUUID();
    private final UUID restaurantId = UUID.randomUUID();
    private final UUID rider = UUID.randomUUID();
    private final AuthUser customer = new AuthUser(UUID.randomUUID(), Role.CUSTOMER);

    private final JsonMapper json = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE).build();
    private TrackingHub hub;
    private TrackingService service;
    private MockMvc mvc;

    @RestController
    class StreamController {
        @GetMapping("/stream")
        SseEmitter stream() {
            return service.subscribe(customer, orderId);
        }
    }

    @BeforeEach
    void setUp() {
        AppProperties properties = mock(AppProperties.class);
        when(properties.tracking()).thenReturn(new AppProperties.Tracking(Duration.ofSeconds(15),
                Duration.ofMinutes(30), 1.3, Duration.ofMinutes(2), Duration.ofSeconds(15), MAX_STREAMS,
                Duration.ofHours(2), Duration.ofSeconds(15), 200));
        EtaCalculator eta = new EtaCalculator(1.3, Duration.ofMinutes(2), new SpeedModel(0.3, 2.78, 9.72, 5.56));
        hub = new TrackingHub(eta, properties, Runnable::run);
        service = new TrackingService(orders, restaurants, locations, eta, hub, properties);
        when(restaurants.findById(restaurantId))
                .thenReturn(Optional.of(new Restaurant(restaurantId, "R", 12.97, 77.59, 15)));
        when(locations.riderPosition(any())).thenReturn(Optional.empty());
        mvc = MockMvcBuilders.standaloneSetup(new StreamController())
                .setMessageConverters(new JacksonJsonHttpMessageConverter(json)).build();
    }

    private OrderView view(OrderStatus status, UUID riderId) {
        return new OrderView(orderId, status, new BigDecimal("100.00"), PaymentStatus.PAID, customer.id(),
                restaurantId, riderId, List.of(), new BigDecimal("80.00"), new BigDecimal("20.00"), BigDecimal.ONE,
                new DropoffView(12.99, 77.59, null), PROMISED_AT, null, null, false, null, null, PROMISED_AT,
                PROMISED_AT,
                List.of());
    }

    private void orderReads(OrderView first, OrderView second) {
        when(orders.get(customer, orderId)).thenReturn(first, second);
    }

    private MvcResult open() throws Exception {
        return mvc.perform(get("/stream")).andReturn();
    }

    private static List<String> events(MvcResult stream) throws Exception {
        return stream.getResponse().getContentAsString().lines().filter(l -> l.startsWith("event:"))
                .map(l -> l.substring("event:".length()).trim()).toList();
    }

    private static boolean ended(MvcResult stream) {
        return WebAsyncUtils.getAsyncManager(stream.getRequest()).hasConcurrentResult();
    }

    // ------------------------------------------------------------------ changes missed while connecting

    @Test
    void anUnchangedOrderGetsOnlyItsSnapshotAndStaysOpen() throws Exception {
        orderReads(view(OrderStatus.READY, rider), view(OrderStatus.READY, rider));

        MvcResult stream = open();

        assertThat(events(stream)).containsExactly("snapshot");
        assertThat(ended(stream)).isFalse();
        assertThat(hub.openStreams()).isEqualTo(1);
        verify(orders, times(2)).get(customer, orderId);

        hub.onMessage(TrackingMessage.status(orderId, OrderStatus.READY, OrderStatus.PICKED_UP));
        assertThat(events(stream)).as("live afterwards").containsExactly("snapshot", "status");
    }

    @Test
    void aStatusChangeMissedWhileConnectingIsReplayed() throws Exception {
        orderReads(view(OrderStatus.READY, rider), view(OrderStatus.PICKED_UP, rider));

        MvcResult stream = open();

        assertThat(events(stream)).containsExactly("snapshot", "status");
        assertThat(stream.getResponse().getContentAsString())
                .contains("\"from\":\"READY\"").contains("\"status\":\"PICKED_UP\"");
        assertThat(ended(stream)).isFalse();
        assertThat(hub.openStreams()).isEqualTo(1);
    }

    @Test
    void anAssignmentMissedWhileConnectingIsReplayed() throws Exception {
        orderReads(view(OrderStatus.READY, null), view(OrderStatus.READY, rider));

        MvcResult stream = open();

        assertThat(events(stream)).containsExactly("snapshot", "assigned");
        assertThat(stream.getResponse().getContentAsString()).contains("\"rider_id\":\"" + rider + "\"");
        assertThat(ended(stream)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"DELIVERED", "CANCELLED"})
    void aFinalStatusMissedWhileConnectingStillEndsTheStream(OrderStatus terminal) throws Exception {
        orderReads(view(OrderStatus.READY, null), view(terminal, rider));

        MvcResult stream = open();

        assertThat(events(stream)).containsExactly("snapshot", "assigned", "status");
        assertThat(ended(stream)).as("must not stay open until the 30 min timeout").isTrue();
        assertThat(hub.trackedOrders()).isZero();
    }

    /**
     * The second read can fail (e.g. pool exhausted → 503). The client gets an error, so nobody will ever read or
     * close that emitter: if it stays registered, it keeps a slot of the per-order limit and buffers every event.
     */
    @Test
    void aFailingSecondReadLeavesNoStreamBehind() {
        when(orders.get(customer, orderId)).thenReturn(view(OrderStatus.READY, rider))
                .thenThrow(new DataAccessResourceFailureException("pool exhausted"));

        assertThatThrownBy(() -> service.subscribe(customer, orderId))
                .isInstanceOf(DataAccessResourceFailureException.class);

        assertThat(hub.openStreams()).as("leaked streams").isZero();
    }

    /** A PICKED_UP message was lost while an earlier viewer watched: the next viewer's read repairs the hub for both. */
    @Test
    void aStatusTheHubNeverHeardOfIsCaughtUpWhenAnotherViewerConnects() throws Exception {
        Recorder earlier = new Recorder();
        hub.register(orderId, OrderStatus.READY, rider, new EtaCalculator.Route(12.97, 77.59, 12.99, 77.59), earlier);
        orderReads(view(OrderStatus.PICKED_UP, rider), view(OrderStatus.PICKED_UP, rider));

        open();
        hub.onMessage(new TrackingMessage(TrackingMessage.LOCATION, orderId, rider, 12.98, 77.59, null, 5.0, 1L, null,
                null));

        assertThat(earlier.events).containsExactly("status", "location", "eta");
        assertThat(earlier.raw.getLast()).contains("TO_DROPOFF");
    }

    // ------------------------------------------------------------------ eta_seconds of the order JSON

    @Test
    void theOrderEtaIsNullInsteadOfAnErrorWhenItCannotBeComputed() {
        when(locations.riderPosition(rider)).thenReturn(Optional.of(new RiderPosition(12.98, 77.59, null, 5.0, 7L)));
        assertThat(service.etaSeconds(view(OrderStatus.PICKED_UP, rider))).isBetween(285L, 295L);

        when(restaurants.findById(restaurantId)).thenThrow(new DataAccessResourceFailureException("pool exhausted"));
        assertThat(service.etaSeconds(view(OrderStatus.PICKED_UP, rider))).isNull();

        when(locations.riderPosition(rider)).thenThrow(new RedisUnavailableException("rider_position", true, 1, null));
        assertThat(service.etaSeconds(view(OrderStatus.PICKED_UP, rider))).isNull();
    }

    // ------------------------------------------------------------------ snapshot

    @Test
    void theSnapshotHasThePositionTheEtaAndTheRoute() throws Exception {
        orderReads(view(OrderStatus.PICKED_UP, rider), view(OrderStatus.PICKED_UP, rider));
        when(locations.riderPosition(rider)).thenReturn(Optional.of(new RiderPosition(12.98, 77.59, 45.0, 5.0, 7L)));

        String data = open().getResponse().getContentAsString().lines().filter(l -> l.startsWith("data:"))
                .findFirst().orElseThrow().substring("data:".length());
        JsonNode snapshot = json.readTree(data);

        assertThat(snapshot.path("rider").path("lat").asDouble()).isEqualTo(12.98);
        assertThat(snapshot.path("rider").path("lng").asDouble()).isEqualTo(77.59);
        assertThat(snapshot.path("rider").path("heading").asDouble()).isEqualTo(45.0);
        assertThat(snapshot.path("rider").path("ts").asLong()).isEqualTo(7);
        assertThat(snapshot.path("eta_phase").asString()).isEqualTo("TO_DROPOFF");
        assertThat(snapshot.path("eta_seconds").asLong()).isBetween(285L, 295L); // ≈ 1112 m × 1.3 / 5 m/s
        assertThat(snapshot.path("pickup").path("lat").asDouble()).isEqualTo(12.97);
        assertThat(snapshot.path("dropoff").path("lat").asDouble()).isEqualTo(12.99);
        assertThat(Instant.parse(snapshot.path("promised_at").asString())).isEqualTo(PROMISED_AT);
    }

    @Test
    void withRedisDownTheClientStillGetsASnapshotWithoutPositionAndAnOpenStream() throws Exception {
        orderReads(view(OrderStatus.PICKED_UP, rider), view(OrderStatus.PICKED_UP, rider));
        when(locations.riderPosition(rider)).thenThrow(new RedisUnavailableException("rider_position", true, 1, null));

        MvcResult stream = open();

        assertThat(stream.getResponse().getStatus()).isEqualTo(200);
        assertThat(events(stream)).containsExactly("snapshot");
        assertThat(stream.getResponse().getContentAsString()).contains("\"status\":\"PICKED_UP\"")
                .contains("\"rider_id\":\"" + rider + "\"").contains("\"rider\":null").contains("\"eta_seconds\":null");
        assertThat(hub.openStreams()).isEqualTo(1);
    }

    @Test
    void withoutARiderRedisIsNotAsked() throws Exception {
        orderReads(view(OrderStatus.PLACED, null), view(OrderStatus.PLACED, null));

        assertThat(events(open())).containsExactly("snapshot");

        verifyNoInteractions(locations);
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"DELIVERED", "CANCELLED"})
    void aFinishedOrderGetsItsSnapshotThenTheEndAndIsNeverRegistered(OrderStatus terminal) throws Exception {
        orderReads(view(terminal, rider), view(terminal, rider));

        MvcResult stream = open();

        assertThat(events(stream)).containsExactly("snapshot");
        assertThat(ended(stream)).isTrue();
        assertThat(hub.trackedOrders()).isZero();
    }

    // ------------------------------------------------------------------ refused

    @Test
    void aboveTheLimitIsRateLimitedAndTheOpenStreamsAreUntouched() {
        when(orders.get(customer, orderId)).thenReturn(view(OrderStatus.READY, rider));
        Recorder first = new Recorder();
        EtaCalculator.Route route = new EtaCalculator.Route(12.97, 77.59, 12.99, 77.59);
        hub.register(orderId, OrderStatus.READY, rider, route, first);
        for (int i = 1; i < MAX_STREAMS; i++) {
            hub.register(orderId, OrderStatus.READY, rider, route, new Recorder());
        }

        assertThatThrownBy(() -> service.subscribe(customer, orderId))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.code()).isEqualTo(ErrorCode.RATE_LIMITED);
                    assertThat(e.details()).containsEntry("order_id", orderId);
                });

        assertThat(hub.openStreams()).isEqualTo(MAX_STREAMS);
        assertThat(first.completed).isFalse();
        assertThat(first.events).isEmpty();
    }

    @Test
    void aCallerThatMayNotSeeTheOrderIsNeverRegistered() {
        when(orders.get(customer, orderId)).thenThrow(new ApiException(ErrorCode.FORBIDDEN, "Not your order"));

        assertThatThrownBy(() -> service.subscribe(customer, orderId))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.FORBIDDEN));

        assertThat(hub.trackedOrders()).isZero();
        verifyNoInteractions(locations);
    }
}

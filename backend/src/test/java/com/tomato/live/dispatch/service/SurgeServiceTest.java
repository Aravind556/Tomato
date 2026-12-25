package com.tomato.live.dispatch.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.geo.Geo;
import com.tomato.live.common.geo.GeoCell;
import com.tomato.live.common.redis.RedisUnavailableException;
import com.tomato.live.dispatch.service.SurgeService.HotCell;
import com.tomato.live.orders.repository.OrderRepository;
import com.tomato.live.orders.repository.OrderRepository.WaitingOrders;
import com.tomato.live.riders.repository.LocationStore;
import com.tomato.live.riders.repository.RiderRepository;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SurgeServiceTest {

    private static final double LAT = 12.97;
    private static final double LNG = 77.59;
    private static final AppProperties.Surge CONFIG = config(Duration.ofSeconds(10));

    private final OrderRepository orders = mock(OrderRepository.class);
    private final RiderRepository riders = mock(RiderRepository.class);
    private final LocationStore locations = mock(LocationStore.class);

    private static AppProperties.Surge config(Duration interval) {
        return new AppProperties.Surge(true, interval, 1.5, 3.0, 1.5, 3, 12);
    }

    private record Waiting(double lat, double lng, long orders) implements WaitingOrders {
        @Override
        public double getLat() {
            return lat;
        }

        @Override
        public double getLng() {
            return lng;
        }

        @Override
        public long getOrders() {
            return orders;
        }
    }

    private static List<Geo.Point> ridersAtShop(int n) {
        return Collections.nCopies(n, new Geo.Point(LAT, LNG));
    }

    private static HotCell shopCell(long waiting, int freeRiders) {
        return SurgeService.compute(List.of(new Waiting(LAT, LNG, waiting)), ridersAtShop(freeRiders), CONFIG)
                .get(GeoCell.of(LAT, LNG));
    }

    private SurgeService service(Duration interval) {
        AppProperties properties = mock(AppProperties.class);
        when(properties.surge()).thenReturn(config(interval));
        return new SurgeService(orders, riders, locations, properties);
    }

    @ParameterizedTest
    @CsvSource({"1.0, 1.00", "1.5, 1.00", "1.51, 1.10", "2.25, 1.30", "3.0, 1.50", "40, 1.50"})
    void theMultiplierGrowsWithTheRatioUpToTheMaximum(double ratio, String expected) {
        assertThat(SurgeService.multiplier(ratio, CONFIG)).isEqualByComparingTo(expected);
    }

    @Test
    void aCellIsHotOnlyAboveTheThresholdAndWithEnoughOrders() {
        assertThat(shopCell(3, 2)).as("ratio 1.5").isNull();
        assertThat(shopCell(2, 0)).as("only 2 orders").isNull();
        assertThat(shopCell(9, 4)).satisfies(h -> {
            assertThat(h.waitingOrders()).isEqualTo(9);
            assertThat(h.availableRiders()).isEqualTo(4);
            assertThat(h.ratio()).isEqualTo(2.25);
            assertThat(h.multiplier()).isEqualByComparingTo("1.30");
        });
        assertThat(shopCell(3, 0).multiplier()).as("no rider at all").isEqualByComparingTo("1.50");
    }

    @Test
    void ridersAndOrdersNextDoorCountButNotFarAway() {
        List<Waiting> waiting = List.of(new Waiting(LAT, LNG, 4));
        Geo.Point nextCell = new Geo.Point(LAT + 180.0 / 32_768, LNG);
        Map<GeoCell, HotCell> hot = SurgeService.compute(waiting,
                List.of(nextCell, new Geo.Point(LAT + 0.1, LNG)), CONFIG);

        assertThat(hot.get(GeoCell.of(LAT, LNG)).availableRiders()).isEqualTo(1);
        assertThat(hot).as("a restaurant next door is in the same busy area")
                .containsKey(GeoCell.of(nextCell.lat(), nextCell.lng()));
        assertThat(hot).doesNotContainKey(GeoCell.of(LAT + 0.1, LNG));
    }

    @Test
    void readsNeedARefreshAndAFailedRefreshKeepsThePreviousResult() {
        SurgeService service = service(Duration.ofMinutes(10));
        assertThat(service.multiplierAt(LAT, LNG)).isEqualByComparingTo("1.00");

        when(orders.countWaitingByRestaurant()).thenReturn(List.of(new Waiting(LAT, LNG, 6)));
        when(locations.positions(any())).thenReturn(List.of());
        service.refresh();
        assertThat(service.multiplierAt(LAT, LNG)).isEqualByComparingTo("1.50");
        assertThat(service.isHot(LAT, LNG)).isTrue();

        when(locations.positions(any())).thenThrow(new RedisUnavailableException("positions", true, 1, null));
        assertThatThrownBy(service::refresh).isInstanceOf(RedisUnavailableException.class);
        assertThat(service.multiplierAt(LAT, LNG)).isEqualByComparingTo("1.50");
    }

    @Test
    void anOldResultIsIgnored() throws InterruptedException {
        SurgeService service = service(Duration.ofMillis(1));
        when(orders.countWaitingByRestaurant()).thenReturn(List.of(new Waiting(LAT, LNG, 6)));
        when(locations.positions(any())).thenReturn(List.of());
        service.refresh();
        Thread.sleep(10); // older than three 1 ms intervals

        assertThat(service.multiplierAt(LAT, LNG)).isEqualByComparingTo("1.00");
        assertThat(service.hotCells()).isEmpty();
    }

    @Test
    void ridersAreNotLoadedWhenNothingCanBeHot() {
        when(orders.countWaitingByRestaurant()).thenReturn(List.of(new Waiting(LAT, LNG, 2)));
        service(Duration.ofSeconds(10)).refresh();
        verifyNoInteractions(riders, locations);
    }
}

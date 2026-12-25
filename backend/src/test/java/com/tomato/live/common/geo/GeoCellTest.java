package com.tomato.live.common.geo;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Random;
import org.junit.jupiter.api.Test;

class GeoCellTest {

    @Test
    void geohashMatchesThePublishedExample() {
        assertThat(GeoCell.of(57.64911, 10.40744).geohash()).isEqualTo("u4pruy");
    }

    @Test
    void theCenterOfACellIsInThatCell() {
        Random random = new Random(3);
        for (int i = 0; i < 1_000; i++) {
            GeoCell cell = GeoCell.of(random.nextDouble(-90, 90), random.nextDouble(-180, 180));
            assertThat(GeoCell.of(cell.center().lat(), cell.center().lng())).isEqualTo(cell);
        }
    }

    @Test
    void theAreaIsNineCellsWrapsAtTheDateLineAndStopsAtThePole() {
        assertThat(GeoCell.of(12.97, 77.59).area()).hasSize(9).doesNotHaveDuplicates();
        assertThat(GeoCell.of(0, 180).area()).contains(GeoCell.of(0, -180));
        assertThat(GeoCell.of(90, 0).area()).hasSize(6);
    }
}

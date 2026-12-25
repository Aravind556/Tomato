package com.tomato.live.common.geo;

import java.util.ArrayList;
import java.util.List;

/**
 * A geohash cell of precision 6 (about 1.2 km × 0.6 km at the equator), as its position in the 2^15 × 2^15 grid of
 * longitude ({@code x}) and latitude ({@code y}).
 */
public record GeoCell(int x, int y) {

    private static final int BITS = 15;
    private static final int SIZE = 1 << BITS;
    private static final String BASE32 = "0123456789bcdefghjkmnpqrstuvwxyz";

    public static GeoCell of(double lat, double lng) {
        return new GeoCell(index((lng + 180) / 360), index((lat + 90) / 180));
    }

    private static int index(double fraction) {
        return Math.max(0, Math.min(SIZE - 1, (int) Math.floor(fraction * SIZE)));
    }

    /** This cell and its (up to 8) neighbours; wraps at the date line, stops at the poles. */
    public List<GeoCell> area() {
        List<GeoCell> cells = new ArrayList<>(9);
        for (int dy = -1; dy <= 1; dy++) {
            if (y + dy < 0 || y + dy >= SIZE) {
                continue;
            }
            for (int dx = -1; dx <= 1; dx++) {
                cells.add(new GeoCell(Math.floorMod(x + dx, SIZE), y + dy));
            }
        }
        return cells;
    }

    public Geo.Point center() {
        return new Geo.Point((y + 0.5) * 180 / SIZE - 90, (x + 0.5) * 360 / SIZE - 180);
    }

    /** The standard 6-character geohash: bits interleaved, longitude first, 5 bits per character. */
    public String geohash() {
        StringBuilder hash = new StringBuilder(6);
        int value = 0;
        for (int i = 0; i < 2 * BITS; i++) {
            int source = i % 2 == 0 ? x : y;
            value = value << 1 | source >> (BITS - 1 - i / 2) & 1;
            if (i % 5 == 4) {
                hash.append(BASE32.charAt(value));
                value = 0;
            }
        }
        return hash.toString();
    }
}

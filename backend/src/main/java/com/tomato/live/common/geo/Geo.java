package com.tomato.live.common.geo;

import java.util.random.RandomGenerator;

/** Pure geo helpers on the WGS84 sphere approximation (good to well under 1 % at city scale). */
public final class Geo {

    public static final double EARTH_RADIUS_M = 6_371_008.8;
    private static final double METERS_PER_DEGREE_LAT = Math.toRadians(1) * EARTH_RADIUS_M;

    private Geo() {
    }

    /** A latitude / longitude pair in degrees. */
    public record Point(double lat, double lng) {
    }

    /** Great-circle (straight-line) distance in metres. */
    public static double distanceMeters(double lat1, double lng1, double lat2, double lng2) {
        double phi1 = Math.toRadians(lat1);
        double phi2 = Math.toRadians(lat2);
        double dPhi = Math.toRadians(lat2 - lat1);
        double dLambda = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dPhi / 2) * Math.sin(dPhi / 2)
                + Math.cos(phi1) * Math.cos(phi2) * Math.sin(dLambda / 2) * Math.sin(dLambda / 2);
        return 2 * EARTH_RADIUS_M * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }

    /**
     * A random point whose distance from (lat, lng) is uniform in [minM, maxM] metres, in a uniformly
     * random direction. Latitude is clamped to ±90, longitude wrapped into [-180, 180].
     */
    public static Point randomPointAround(double lat, double lng, double minM, double maxM, RandomGenerator random) {
        double r = minM + (maxM - minM) * random.nextDouble();
        double theta = random.nextDouble() * 2 * Math.PI;
        double dLat = (r * Math.cos(theta)) / METERS_PER_DEGREE_LAT;
        double cosLat = Math.max(1e-6, Math.cos(Math.toRadians(lat)));
        double dLng = (r * Math.sin(theta)) / (METERS_PER_DEGREE_LAT * cosLat);
        double outLat = Math.max(-90, Math.min(90, lat + dLat));
        double outLng = lng + dLng;
        while (outLng > 180) {
            outLng -= 360;
        }
        while (outLng < -180) {
            outLng += 360;
        }
        return new Point(outLat, outLng);
    }
}

package com.tomato.live.riders.service;

import com.tomato.live.common.config.AppProperties;
import com.tomato.live.common.geo.Geo;

/**
 * The rider speed EWMA (PRD §3.6), as pure Java. {@code lua/ping.lua} runs the same arithmetic inside Redis
 * (one round trip per ping); this class is the reference the tests compare it with, and the place later
 * steps (ETA) read the parameters from. All speeds are m/s.
 *
 * @param alpha       weight of the newest sample, in (0, 1]
 * @param minMps      every sample is clamped to at least this (PRD: 10 km/h)
 * @param maxMps      … and at most this (PRD: 35 km/h)
 * @param defaultMps  the EWMA before any sample exists (PRD: 20 km/h)
 */
public record SpeedModel(double alpha, double minMps, double maxMps, double defaultMps) {

    public static double kmhToMps(double kmh) {
        return kmh / 3.6;
    }

    public static SpeedModel of(AppProperties.Riders riders) {
        return new SpeedModel(riders.speedEwmaAlpha(), kmhToMps(riders.etaSpeedMinKmh()),
                kmhToMps(riders.etaSpeedMaxKmh()), kmhToMps(riders.etaSpeedDefaultKmh()));
    }

    /**
     * The next EWMA. {@code previous} null = no EWMA yet; {@code sample} null = this ping carried no usable
     * speed (the EWMA stays, or becomes the default when there is none).
     */
    public double next(Double previous, Double sample) {
        if (sample == null) {
            return previous != null ? previous : defaultMps;
        }
        double clamped = clamp(sample);
        return previous == null ? clamped : alpha * clamped + (1 - alpha) * previous;
    }

    public double clamp(double sample) {
        return Math.max(minMps, Math.min(maxMps, sample));
    }

    /**
     * Speed implied by two stored pings: distance / time, or null when there is no previous ping, the gap is
     * not positive, or it is longer than {@code maxGapMs} (the rider was probably offline in between).
     */
    public static Double derivedSample(Double prevLat, Double prevLng, Long prevTsMs, double lat, double lng,
                                       long tsMs, long maxGapMs) {
        if (prevLat == null || prevLng == null || prevTsMs == null) {
            return null;
        }
        long gap = tsMs - prevTsMs;
        if (gap <= 0 || gap > maxGapMs) {
            return null;
        }
        return Geo.distanceMeters(prevLat, prevLng, lat, lng) / (gap / 1000.0);
    }
}

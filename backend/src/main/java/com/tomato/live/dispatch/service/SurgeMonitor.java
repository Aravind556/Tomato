package com.tomato.live.dispatch.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Recomputes the surge cells every {@code app.surge.interval}. */
@Component
@ConditionalOnBooleanProperty(name = {"app.workers.enabled", "app.surge.enabled"}, matchIfMissing = true)
public class SurgeMonitor {

    private static final Logger log = LoggerFactory.getLogger(SurgeMonitor.class);

    private final SurgeService surge;

    public SurgeMonitor(SurgeService surge) {
        this.surge = surge;
    }

    /** {@code fixedRate} for the same reason as {@code EtaBreachMonitor}: never hold up the fixed-delay tasks. */
    @Scheduled(fixedRateString = "${app.surge.interval:10s}", initialDelayString = "${app.surge.interval:10s}")
    public void tick() {
        try {
            surge.refresh();
        } catch (RuntimeException e) {
            log.warn("event=surge_refresh_failed error={}", e.getClass().getSimpleName()); // the next tick retries
        }
    }
}

package com.tomato.live.common.db;

import com.tomato.live.common.config.AppProperties;
import java.time.Duration;

/** Real {@link DbRetry} instances with tiny backoffs for unit tests in other packages (no Spring context). */
public final class TestDbRetry {

    private TestDbRetry() {
    }

    /** {@code maxAttempts} attempts, backoff 1 ms doubling, capped at 2 ms. */
    public static DbRetry fast(int maxAttempts) {
        return new DbRetry(new AppProperties.CriticalRetry(maxAttempts, Duration.ofMillis(1), Duration.ofMillis(2)));
    }
}

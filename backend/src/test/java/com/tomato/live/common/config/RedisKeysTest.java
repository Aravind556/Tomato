package com.tomato.live.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * DbResetRunner refuses to flush a Redis that holds a key outside {@link RedisKeys#OWNED_PREFIXES}.
 * If a key we write ourselves were not "owned", every restart with DB_RESET_ON_START=true would
 * refuse to start. So every key RedisKeys can produce must be owned, and foreign keys must not be.
 */
class RedisKeysTest {

    /** Public String constants that are not key names. */
    private static final Set<String> NOT_KEYS = Set.of("DISPATCH_GROUP", "ORDER_TRAIL_SUFFIX", "RATE_LIMIT_ORDERS",
            "RATE_LIMIT_PINGS", "RATE_LIMIT_SUPPORT");

    @Test
    void everyKeyConstantAndBuilderOutputIsOwned() throws Exception {
        List<String> keys = new ArrayList<>();
        for (Field f : RedisKeys.class.getDeclaredFields()) {
            int m = f.getModifiers();
            if (Modifier.isPublic(m) && Modifier.isStatic(m) && f.getType() == String.class
                    && !NOT_KEYS.contains(f.getName())) {
                keys.add((String) f.get(null));
            }
        }
        assertThat(keys).as("key constants found by reflection").isNotEmpty();
        UUID id = UUID.randomUUID();
        keys.addAll(List.of(RedisKeys.rider(id), RedisKeys.riderOrders(id), RedisKeys.orderChannel(id),
                RedisKeys.orderTrail(id), RedisKeys.rateLimit("orders", id.toString()), RedisKeys.dispatchEnqueued(id)));

        assertThat(keys).allSatisfy(k -> assertThat(RedisKeys.isOwned(k)).as(k).isTrue());
    }

    @Test
    void theEnqueuedMarkerPrefixMatchesItsBuilder() {
        UUID id = UUID.randomUUID();
        assertThat(RedisKeys.dispatchEnqueued(id)).isEqualTo(RedisKeys.DISPATCH_ENQUEUED_PREFIX + id);
    }

    /** ping.lua builds the trail key from these parts. */
    @Test
    void theTrailPartsMatchItsBuilder() {
        UUID id = UUID.randomUUID();
        assertThat(RedisKeys.orderTrail(id))
                .isEqualTo(RedisKeys.orderChannelPrefix() + id + RedisKeys.ORDER_TRAIL_SUFFIX);
    }

    @Test
    void foreignKeysAreNotOwned() {
        for (String k : List.of("", "foo", "session:abc", "riders", "rider", "rl", "orders:1", "RIDERS:geo",
                "x:riders:geo", "dispatchers")) {
            assertThat(RedisKeys.isOwned(k)).as("'%s'", k).isFalse();
        }
    }
}

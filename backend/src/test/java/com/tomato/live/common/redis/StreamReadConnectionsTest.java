package com.tomato.live.common.redis;

import static org.assertj.core.api.Assertions.assertThat;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

/**
 * Review item 2: the consumers' factory is the shared one with only the command timeout changed (same server,
 * database, client options incl. connect timeout, client name suffix) and no native-connection sharing. No Redis
 * needed: nothing connects until a connection is used.
 */
class StreamReadConnectionsTest {

    @Test
    void copiesTheSharedSettingsAndOnlyRaisesTheCommandTimeout() {
        ClientOptions options = ClientOptions.builder()
                .socketOptions(SocketOptions.builder().connectTimeout(Duration.ofSeconds(1)).build())
                .timeoutOptions(TimeoutOptions.enabled()).build();
        RedisStandaloneConfiguration server = new RedisStandaloneConfiguration("redis.internal", 16379);
        server.setDatabase(3);
        LettuceConnectionFactory shared = new LettuceConnectionFactory(server, LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofMillis(300)).clientOptions(options).clientName("tomato").build());

        StreamReadConnections reads = new StreamReadConnections(shared, Duration.ofSeconds(2));
        try {
            LettuceClientConfiguration cc = reads.clientConfiguration();
            assertThat(cc.getCommandTimeout()).isEqualTo(Duration.ofSeconds(2));
            assertThat(reads.commandTimeout()).isEqualTo(Duration.ofSeconds(2));
            assertThat(cc.getClientOptions()).containsSame(options);
            assertThat(cc.getClientName()).contains("tomato-stream-read");
            assertThat(cc.isUseSsl()).isFalse();
            assertThat(reads.server().getHostName()).isEqualTo("redis.internal");
            assertThat(reads.server().getPort()).isEqualTo(16379);
            assertThat(reads.server().getDatabase()).isEqualTo(3);
            assertThat(reads.sharesNativeConnection()).isFalse();
            assertThat(shared.getClientConfiguration().getCommandTimeout()).as("shared factory untouched")
                    .isEqualTo(Duration.ofMillis(300));
        } finally {
            reads.destroy();
        }
    }
}

package com.tomato.live.common.redis;

import java.time.Duration;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration.LettuceClientConfigurationBuilder;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration.LettuceSslClientConfigurationBuilder;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

/**
 * Connections for blocking stream reads only (the dispatch consumers' {@code XREADGROUP … BLOCK}), from their OWN
 * Lettuce connection factory with a longer command timeout ({@code app.dispatch.consumer-command-timeout}, 2 s).
 * <p>
 * Why: the shared factory's 300 ms command timeout (D18) is right for every other call (fail fast, feed the circuit
 * breaker), but a BLOCK of 200 ms left only ~100 ms for the reply. A reply that arrives after the client gave up
 * still delivered the entry server-side, so it would sit in that consumer's PEL until XAUTOCLAIM (30 s). With its own
 * timeout well above the BLOCK (validated in {@code AppProperties.Dispatch}) that cannot happen on a healthy Redis.
 * <p>
 * Same server, credentials, TLS, client options (connect timeout) and client resources (event loops) as the shared
 * factory: only the command timeout differs, and native-connection sharing is off, so every
 * {@link #getConnection()} owns its own TCP connection (a blocking read never serializes other callers).
 * Deliberately NOT exposed as a {@code RedisConnectionFactory} bean: Spring Boot's Redis auto-configuration backs
 * off when one exists, and nothing else must ever pick this factory up. Standalone Redis only (our deployment).
 */
public final class StreamReadConnections implements DisposableBean {

    private final LettuceConnectionFactory factory;
    private final Duration commandTimeout;

    public StreamReadConnections(LettuceConnectionFactory shared, Duration commandTimeout) {
        this.commandTimeout = commandTimeout;
        LettuceClientConfiguration base = shared.getClientConfiguration();
        LettuceClientConfigurationBuilder builder = LettuceClientConfiguration.builder();
        if (base.isUseSsl()) {
            LettuceSslClientConfigurationBuilder ssl = builder.useSsl();
            if (!base.isVerifyPeer()) {
                ssl.disablePeerVerification();
            }
            if (base.isStartTls()) {
                ssl.startTls();
            }
            builder = ssl.and();
        }
        LettuceClientConfigurationBuilder b = builder;
        base.getClientResources().ifPresent(b::clientResources);
        base.getClientOptions().ifPresent(b::clientOptions);
        base.getClientName().ifPresent(name -> b.clientName(name + "-stream-read"));
        base.getRedisCredentialsProviderFactory().ifPresent(b::redisCredentialsProviderFactory);
        b.commandTimeout(commandTimeout)
                .shutdownTimeout(base.getShutdownTimeout())
                .shutdownQuietPeriod(base.getShutdownQuietPeriod());
        this.factory = new LettuceConnectionFactory(shared.getStandaloneConfiguration(), b.build());
        this.factory.setShareNativeConnection(false);
        this.factory.afterPropertiesSet();
        this.factory.start();
    }

    /** A new connection for one consumer; the caller closes it. */
    public RedisConnection getConnection() {
        return factory.getConnection();
    }

    public Duration commandTimeout() {
        return commandTimeout;
    }

    LettuceClientConfiguration clientConfiguration() {
        return factory.getClientConfiguration();
    }

    RedisStandaloneConfiguration server() {
        return factory.getStandaloneConfiguration();
    }

    boolean sharesNativeConnection() {
        return factory.getShareNativeConnection();
    }

    @Override
    public void destroy() {
        factory.destroy();
    }
}

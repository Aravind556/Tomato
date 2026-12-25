package com.tomato.live.common.redis;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

/** Loads Lua scripts from the classpath. Several paths are joined in order, so scripts can share local functions. */
public final class RedisScripts {

    private RedisScripts() {
    }

    /** A script that returns an array. */
    @SuppressWarnings("rawtypes")
    public static RedisScript<List> list(String... paths) {
        return new DefaultRedisScript<>(read(paths), List.class);
    }

    public static String read(String... paths) {
        return Arrays.stream(paths).map(RedisScripts::readOne).collect(Collectors.joining("\n"));
    }

    private static String readOne(String path) {
        try (var in = new ClassPathResource(path).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read " + path, e);
        }
    }
}

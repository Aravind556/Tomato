package com.tomato.live.testsupport;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * A tiny Server-Sent Events client for ITs: opens the stream, parses {@code event:} / {@code data:} blocks on a
 * virtual thread, and lets the test await named events. Comments ({@code : heartbeat}) are counted, not queued.
 * Lines that are none of these are kept in {@link #foreignLines()}: a healthy stream has none.
 */
public final class SseClient implements AutoCloseable {

    /** One SSE event; {@code data} is the raw (JSON) text. */
    public record Event(String name, String data) {
    }

    private static final Event END = new Event("<end>", "");

    private final HttpClient client = HttpClient.newHttpClient();
    private final BlockingQueue<Event> queue = new LinkedBlockingQueue<>();
    private final List<Event> seen = new CopyOnWriteArrayList<>();
    private final List<String> foreignLines = new CopyOnWriteArrayList<>();
    private final HttpResponse<Stream<String>> response;
    private volatile int comments;

    private SseClient(URI uri) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri).header("Accept", "text/event-stream").GET().build();
        this.response = client.send(request, HttpResponse.BodyHandlers.ofLines()); // returns once headers arrive
        Thread.ofVirtual().name("sse-test-reader").start(this::read);
    }

    /** Opens {@code http://localhost:<port><pathAndQuery>}; returns after the response headers arrived. */
    public static SseClient open(int port, String pathAndQuery) {
        try {
            return new SseClient(URI.create("http://localhost:" + port + pathAndQuery));
        } catch (Exception e) {
            throw new IllegalStateException("could not open SSE stream " + pathAndQuery, e);
        }
    }

    public int status() {
        return response.statusCode();
    }

    public String contentType() {
        return response.headers().firstValue("Content-Type").orElse("");
    }

    private void read() {
        String name = "message";
        StringBuilder data = new StringBuilder();
        try (Stream<String> lines = response.body()) {
            for (String line : (Iterable<String>) lines::iterator) {
                if (line.isEmpty()) {
                    if (!data.isEmpty()) {
                        Event e = new Event(name, data.toString());
                        seen.add(e);
                        queue.add(e);
                    }
                    name = "message";
                    data.setLength(0);
                } else if (line.startsWith(":")) {
                    comments++;
                } else if (line.startsWith("event:")) {
                    name = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                    if (!data.isEmpty()) {
                        data.append('\n');
                    }
                    data.append(line.substring(5).stripLeading());
                } else {
                    foreignLines.add(line);
                }
            }
        } catch (RuntimeException e) {
            // closed by the test or the server
        } finally {
            queue.add(END);
        }
    }

    /** The next event named {@code name}, skipping others (they stay in {@link #seen()}); fails on timeout / end. */
    public Event await(String name, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        try {
            while (true) {
                long left = deadline - System.nanoTime();
                Event e = left <= 0 ? null : queue.poll(left, TimeUnit.NANOSECONDS);
                if (e == null) {
                    throw new AssertionError("no '" + name + "' event within " + timeout + "; seen: " + seen);
                }
                if (e == END) {
                    queue.add(END);
                    throw new AssertionError("stream ended before a '" + name + "' event; seen: " + seen);
                }
                if (e.name().equals(name)) {
                    return e;
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted", ie);
        }
    }

    /** True when the server closed the stream within {@code timeout}. */
    public boolean awaitEnd(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        try {
            while (true) {
                long left = deadline - System.nanoTime();
                Event e = left <= 0 ? null : queue.poll(left, TimeUnit.NANOSECONDS);
                if (e == null) {
                    return false;
                }
                if (e == END) {
                    queue.add(END);
                    return true;
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public List<Event> seen() {
        return List.copyOf(seen);
    }

    /** Lines that are not {@code event:}, {@code data:}, a comment or blank (e.g. JSON written into the stream). */
    public List<String> foreignLines() {
        return List.copyOf(foreignLines);
    }

    public int comments() {
        return comments;
    }

    @Override
    public void close() {
        client.shutdownNow();
    }
}

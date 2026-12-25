package com.tomato.live.tracking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** One stream's queue and writer, with real writer threads where it matters. No HTTP involved. */
class StreamWriterTest {

    /** Records what is sent, how often it is completed, and whether two sends ever overlap. */
    private static class Sink extends SseEmitter {
        final List<String> sent = new CopyOnWriteArrayList<>();
        final AtomicInteger completions = new AtomicInteger();
        final AtomicInteger active = new AtomicInteger();
        volatile boolean overlapped;
        volatile Throwable error;

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            overlapped |= active.incrementAndGet() > 1;
            StringBuilder text = new StringBuilder();
            builder.build().forEach(d -> text.append(d.getData()));
            sent.add(text.toString().trim());
            active.decrementAndGet();
        }

        @Override
        public void complete() {
            completions.incrementAndGet();
        }

        @Override
        public void completeWithError(Throwable ex) {
            error = ex;
        }
    }

    private static SseEmitter.SseEventBuilder event(int n) {
        return SseEmitter.event().comment("e" + n);
    }

    @Test
    void eventsKeepTheirOrderAndTheStreamEndsOnceAfterTheLastOne() throws Exception {
        int events = StreamWriter.MAX_QUEUED; // never more waiting than fit
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int round = 0; round < 200; round++) {
                Sink sink = new Sink();
                StreamWriter writer = new StreamWriter(sink, pool, () -> { });
                for (int i = 0; i < events; i++) {
                    writer.offer(event(i));
                }
                CountDownLatch start = new CountDownLatch(1);
                for (int t = 0; t < 4; t++) { // several closers racing the writer
                    pool.execute(() -> {
                        try {
                            start.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        writer.close();
                        writer.offer(event(-1)); // after close: ignored
                    });
                }
                start.countDown();
                await().pollInterval(Duration.ofMillis(1)).atMost(Duration.ofSeconds(5))
                        .until(() -> sink.completions.get() > 0);

                assertThat(sink.sent).hasSize(events);
                for (int i = 0; i < events; i++) {
                    assertThat(sink.sent.get(i)).endsWith("e" + i);
                }
                assertThat(sink.overlapped).as("two writers at once").isFalse();
                assertThat(sink.completions).hasValue(1);
            }
        }
    }

    private static Sink failingWith(RuntimeException failure) {
        return new Sink() {
            @Override
            public void send(SseEventBuilder builder) {
                throw failure;
            }
        };
    }

    @Test
    void anEventThatCannotBeWrittenEndsTheRequestInsteadOfLeavingItSilent() {
        AtomicInteger dead = new AtomicInteger();
        IllegalStateException failure =
                new IllegalStateException("Failed to send", new IllegalArgumentException("not serializable"));
        Sink sink = failingWith(failure);

        new StreamWriter(sink, Runnable::run, dead::incrementAndGet).offer(event(1));

        assertThat(sink.error).isSameAs(failure);
        assertThat(dead).hasValue(1);
    }

    @Test
    void aClientThatIsGoneIsLeftToTheContainer() {
        for (RuntimeException gone : List.of(new IllegalStateException("already completed"),
                new IllegalStateException("Failed to send", new UncheckedIOException(new IOException("Broken pipe"))))) {
            AtomicInteger dead = new AtomicInteger();
            Sink sink = failingWith(gone);

            new StreamWriter(sink, Runnable::run, dead::incrementAndGet).offer(event(1));

            assertThat(sink.error).isNull();
            assertThat(dead).hasValue(1);
        }
    }
}

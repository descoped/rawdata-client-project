package io.descoped.rawdata.provider.avro;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The engine's contract for a fetched value, on its own: what the gcs and s3 credential tests rely on.
 */
@Timeout(30)
class AvroSingleFetchTest {

    private static final Duration REFRESH = Duration.ofMinutes(5);
    private static final Duration HELD = Duration.ofMinutes(1);

    private final MutableClock clock = new MutableClock(Instant.parse("2026-11-30T12:00:00Z"));
    private final AtomicInteger fetches = new AtomicInteger();

    /** A failure of this kind stays this kind when shared, as a store's refusal does. */
    static final class Refused extends IOException {
        private static final long serialVersionUID = 1L;

        Refused(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private AvroSingleFetch<String> single(AvroSingleFetch.Source<String> source) {
        return new AvroSingleFetch<>("a value", source, clock, REFRESH, HELD,
                e -> e instanceof IOException io ? io : new IOException("wrapped: " + e, e),
                failure -> failure instanceof Refused ? new Refused(failure.getMessage(), failure) : new IOException(failure.getMessage(), failure));
    }

    private AvroSingleFetch.Fetched<String> value(Duration lifetime) {
        int n = fetches.incrementAndGet();
        return new AvroSingleFetch.Fetched<>("v" + n, lifetime == null ? null : clock.instant().plus(lifetime));
    }

    @Test
    void aValueThatNeverExpiresIsFetchedOnceUntilInvalidated() throws IOException {
        AvroSingleFetch<String> single = single(() -> value(null));
        assertEquals("v1", single.get());
        clock.add(Duration.ofDays(365));
        assertEquals("v1", single.get(), "never fetched again");
        single.invalidate("other");
        assertEquals("v1", single.get(), "another value's refusal changes nothing");
        single.invalidate("v1");
        assertEquals("v2", single.get(), "fetched again once refused");
    }

    @Test
    void aValueIsKeptUntilTheRefreshMarginOrHalfItsLife() throws IOException {
        AvroSingleFetch<String> single = single(() -> value(Duration.ofHours(1)));
        assertEquals("v1", single.get());
        clock.add(Duration.ofMinutes(54));
        assertEquals("v1", single.get());
        clock.add(Duration.ofMinutes(1));
        assertEquals("v2", single.get(), "five minutes before it expires");
        assertEquals(Duration.ofMinutes(55), AvroSingleFetch.lifetime(Duration.ofHours(1), REFRESH));
        assertEquals(Duration.ofMinutes(2), AvroSingleFetch.lifetime(Duration.ofMinutes(4), REFRESH), "half of a short life");
    }

    @Test
    void aFailureIsKeptForAMomentAndKeepsItsKind() throws IOException {
        AtomicInteger asked = new AtomicInteger();
        AvroSingleFetch<String> single = single(() -> {
            asked.incrementAndGet();
            throw new Refused("refused", null);
        });
        assertInstanceOf(Refused.class, assertThrows(IOException.class, single::get));
        assertInstanceOf(Refused.class, assertThrows(IOException.class, single::get), "the kept failure, a refusal still");
        assertEquals(1, asked.get(), "one fetch while the failure is kept");
        clock.add(AvroSingleFetch.FAILURE_KEPT);
        assertThrows(Refused.class, single::get);
        assertEquals(2, asked.get(), "fetched again after it");
    }

    @Test
    void theHeldValueIsUsedWhileAFetchFailsOutsideItsHeldMargin() throws IOException {
        AtomicInteger calls = new AtomicInteger();
        AvroSingleFetch<String> single = single(() -> {
            if (calls.incrementAndGet() > 1) {
                throw new IllegalStateException("down");
            }
            return value(Duration.ofHours(1));
        });
        assertEquals("v1", single.get());
        clock.add(Duration.ofMinutes(56));
        assertEquals("v1", single.get(), "still good beyond the held margin");
        clock.add(Duration.ofMinutes(3).plusSeconds(30));
        IOException failed = assertThrows(IOException.class, single::get, "within its last minute");
        assertTrue(failed.getMessage().startsWith("wrapped: "), "a RuntimeException becomes the store's failure: " + failed);
    }

    @Test
    void anErrorEndsTheWaitersAndIsNotKept() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        AvroSingleFetch<String> single = single(() -> {
            if (calls.incrementAndGet() == 1) {
                entered.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new AssertionError("an Error from the source");
            }
            return value(Duration.ofHours(1));
        });
        CompletableFuture<String> fetcher = CompletableFuture.supplyAsync(() -> getUnchecked(single));
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        CompletableFuture<String> waiter = new CompletableFuture<>();
        Thread waiting = new Thread(() -> {
            try {
                waiter.complete(single.get());
            } catch (IOException | RuntimeException e) {
                waiter.completeExceptionally(e);
            }
        });
        waiting.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (waiting.getState() != Thread.State.WAITING) {
            assertTrue(System.nanoTime() < deadline, "the second caller waits for the fetch");
            waiting.join(10);
        }
        release.countDown();
        ExecutionException ended = assertThrows(ExecutionException.class, () -> waiter.get(10, TimeUnit.SECONDS));
        assertInstanceOf(IOException.class, ended.getCause(), "the waiter does not wait for ever");
        assertInstanceOf(AssertionError.class, assertThrows(ExecutionException.class, () -> fetcher.get(10, TimeUnit.SECONDS)).getCause());
        assertEquals("v1", single.get(), "an Error is not kept: the next call fetches");
    }

    @Test
    void aValueIsRequired() {
        assertThrows(NullPointerException.class, () -> new AvroSingleFetch.Fetched<String>(null, null));
        AvroSingleFetch.Fetched<String> fetched = new AvroSingleFetch.Fetched<>("v", null);
        assertSame(null, fetched.expiresAt());
    }

    private static String getUnchecked(AvroSingleFetch<String> single) {
        try {
            return single.get();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        synchronized void add(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public synchronized Instant instant() {
            return now;
        }
    }
}

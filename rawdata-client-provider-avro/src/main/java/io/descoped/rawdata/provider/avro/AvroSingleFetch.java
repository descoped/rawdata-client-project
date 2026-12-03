package io.descoped.rawdata.provider.avro;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * Something a store fetches and keeps until shortly before it expires, such as an access token or temporary
 * credentials, shared by the stores that need it (gcs's tokens, s3's credentials).
 * <ul>
 *     <li>One fetch runs at a time, outside any lock, and every caller that needs the value meanwhile takes its
 *     outcome.</li>
 *     <li>A value is kept until the refresh margin before it expires, but at least until half its lifetime is over,
 *     so a short-lived value is not fetched on every call.</li>
 *     <li>A failed fetch is every caller's answer for {@link #FAILURE_KEPT}, so callers failing at once do not each
 *     ask the source again, one after another, while it is down or hangs. If the kept value is still good beyond the
 *     held margin, it is used instead, and the next fetch is {@link #FAILURE_KEPT} away.</li>
 *     <li>An interrupt of the fetching thread is its own: its waiters fetch again, and nothing is kept.</li>
 * </ul>
 *
 * @param <T> the value
 */
// "exports": @Nullable in a signature, and JSpecify is not transitive on purpose; users never need it.
@SuppressWarnings("exports")
public final class AvroSingleFetch<T> {

    /** How long a failed fetch is the answer for every caller, before one fetches again. */
    public static final Duration FAILURE_KEPT = Duration.ofSeconds(1);

    /**
     * A value and when it expires.
     *
     * @param value     the value
     * @param expiresAt when it expires, or null if never
     * @param <T>       the value's type
     */
    public record Fetched<T>(T value, @Nullable Instant expiresAt) {

        /**
         * Checks the value.
         *
         * @param value     the value
         * @param expiresAt when it expires, or null if never
         */
        public Fetched {
            Objects.requireNonNull(value, "value");
        }
    }

    /**
     * Where the value is fetched from.
     *
     * @param <T> the value's type
     */
    @FunctionalInterface
    public interface Source<T> {

        /**
         * Fetches the value.
         *
         * @return it, and when it expires
         * @throws IOException if it cannot be had
         */
        Fetched<T> fetch() throws IOException;
    }

    private final String what;
    private final Source<T> source;
    private final Clock clock;
    private final Duration refreshMargin;
    private final Duration heldMargin;
    private final Function<Exception, IOException> failure;
    private final UnaryOperator<IOException> copy;

    private @Nullable Fetched<T> held; // guarded by this
    private @Nullable Instant refreshAt; // guarded by this: when the held value is fetched again (null: never)
    private @Nullable CompletableFuture<T> fetching; // guarded by this: the fetch in flight
    private @Nullable IOException failed; // guarded by this: the last fetch's failure
    private Instant failedUntil = Instant.MIN; // guarded by this

    /**
     * A value fetched from a source.
     *
     * @param what          what is fetched, for messages ("credentials", "an access token")
     * @param source        where it is fetched from
     * @param clock         the time
     * @param refreshMargin how long before it expires a value is fetched again
     * @param heldMargin    how long before it expires a held value is no longer used when a fetch fails
     * @param failure       what a fetch's failure becomes, an {@link IOException} or a {@link RuntimeException}
     * @param copy          a failure shared with a caller, for its own thread, of the same kind
     */
    public AvroSingleFetch(String what, Source<T> source, Clock clock, Duration refreshMargin, Duration heldMargin,
                           Function<Exception, IOException> failure, UnaryOperator<IOException> copy) {
        this.what = Objects.requireNonNull(what, "what");
        this.source = Objects.requireNonNull(source, "source");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.refreshMargin = Objects.requireNonNull(refreshMargin, "refreshMargin");
        this.heldMargin = Objects.requireNonNull(heldMargin, "heldMargin");
        this.failure = Objects.requireNonNull(failure, "failure");
        this.copy = Objects.requireNonNull(copy, "copy");
    }

    /**
     * The value: the held one while it is fresh, otherwise the outcome of a fetch, this caller's or the one in flight.
     *
     * @return the value
     * @throws IOException if it cannot be had: the fetch's failure, or the kept one, as {@code copy} makes it
     */
    public T get() throws IOException {
        while (true) {
            CompletableFuture<T> outcome;
            boolean fetcher = false;
            synchronized (this) {
                Instant now = clock.instant();
                if (held != null && (refreshAt == null || now.isBefore(refreshAt))) {
                    return held.value();
                }
                if (failed != null && now.isBefore(failedUntil)) {
                    throw copy.apply(failed);
                }
                if (fetching == null) {
                    fetching = new CompletableFuture<>();
                    fetcher = true;
                }
                outcome = fetching;
            }
            @Nullable T value = fetcher ? fetch(outcome) : await(outcome);
            if (value != null) {
                return value;
            }
            // the fetcher was interrupted: its interrupt is its own, so this caller fetches again
        }
    }

    /**
     * Drops the held value if it is this one, which its service refused, so the next call fetches again.
     *
     * @param rejected the value the service refused
     */
    public synchronized void invalidate(T rejected) {
        if (held != null && held.value().equals(rejected)) {
            held = null;
        }
    }

    /**
     * How long a value with this lifetime is used: until the refresh margin before it expires, but at least until half
     * its lifetime is over.
     *
     * @param expiresIn     its lifetime
     * @param refreshMargin how long before it expires it is fetched again
     * @return how long it is used
     */
    public static Duration lifetime(Duration expiresIn, Duration refreshMargin) {
        Duration half = expiresIn.dividedBy(2);
        Duration beforeExpiry = expiresIn.minus(refreshMargin);
        return beforeExpiry.compareTo(half) > 0 ? beforeExpiry : half;
    }

    /**
     * The outcome a fetcher that was interrupted hands its waiters: no value and no failure of theirs.
     */
    private static final class FetcherInterrupted extends IOException {
        private static final long serialVersionUID = 1L;

        FetcherInterrupted() {
            super("the fetching thread was interrupted");
        }
    }

    /**
     * Fetches, outside the lock, and hands the outcome to every caller waiting for it.
     */
    private T fetch(CompletableFuture<T> outcome) throws IOException {
        try {
            Instant asked = clock.instant();
            Fetched<T> fetched = source.fetch();
            synchronized (this) {
                held = fetched;
                refreshAt = fetched.expiresAt() == null ? null
                        : asked.plus(lifetime(Duration.between(asked, fetched.expiresAt()), refreshMargin));
                failed = null;
                fetching = null;
            }
            outcome.complete(fetched.value());
            return fetched.value();
        } catch (IOException | RuntimeException e) {
            if (Thread.currentThread().isInterrupted()) { // this thread's interrupt, not the source's failure
                end(outcome, new FetcherInterrupted(), false);
                throw e instanceof InterruptedIOException interrupted ? interrupted : interrupted(e);
            }
            IOException shared = failure.apply(e);
            @Nullable T kept = kept();
            if (kept != null) { // the held value is still good: used, and the fetch tried again shortly
                outcome.complete(kept);
                return kept;
            }
            end(outcome, shared, true);
            throw shared; // the same failure the waiting callers get
        } finally {
            if (!outcome.isDone()) { // an Error: the waiting callers must not wait for ever
                end(outcome, failure.apply(new IllegalStateException("fetching " + what + " ended without an outcome")), false);
            }
        }
    }

    /**
     * Ends a fetch that failed: no fetch is in flight any more, the waiting callers get the failure, and it is kept
     * for {@link #FAILURE_KEPT} if it is the source's.
     */
    private void end(CompletableFuture<T> outcome, IOException failure, boolean keep) {
        synchronized (this) {
            fetching = null;
            if (keep) {
                failed = failure;
                failedUntil = clock.instant().plus(FAILURE_KEPT);
            }
        }
        outcome.completeExceptionally(failure);
    }

    /**
     * After a fetch failed: the held value if it is good for longer than the held margin, with the next fetch
     * {@link #FAILURE_KEPT} away; otherwise null.
     */
    private synchronized @Nullable T kept() {
        Instant now = clock.instant();
        fetching = null;
        if (held == null || held.expiresAt() != null && !now.isBefore(held.expiresAt().minus(heldMargin))) {
            return null;
        }
        refreshAt = now.plus(FAILURE_KEPT);
        return held.value();
    }

    private InterruptedIOException interrupted(Exception cause) {
        InterruptedIOException interrupted = new InterruptedIOException("Interrupted while fetching " + what);
        interrupted.initCause(cause);
        return interrupted;
    }

    private @Nullable T await(CompletableFuture<T> outcome) throws IOException {
        try {
            return outcome.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            InterruptedIOException interrupted = new InterruptedIOException("Interrupted while waiting for " + what);
            interrupted.initCause(e);
            throw interrupted;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof FetcherInterrupted) {
                return null;
            }
            throw copy.apply((IOException) e.getCause());
        }
    }
}

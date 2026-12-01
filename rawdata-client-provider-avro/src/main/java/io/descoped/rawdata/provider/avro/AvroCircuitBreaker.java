package io.descoped.rawdata.provider.avro;

import org.jspecify.annotations.Nullable;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * The circuit breaker of a client's uploads, across its topics, the same in every provider on the engine. A store
 * retries each request itself; when an upload still fails, the breaker counts it:
 * <ul>
 *     <li><b>closed</b>: uploads run. After {@code avro-file.upload.circuit-breaker.failures} uploads in a row fail, it
 *     opens. A successful upload resets the count;</li>
 *     <li><b>open</b>: no upload starts for {@code avro-file.upload.circuit-breaker.open-seconds}. The windows stay on
 *     the local disk, and a publish that would make a topic's waiting windows more than
 *     {@code avro-file.max.pending-uploads} fails fast, writing nothing;</li>
 *     <li><b>half open</b>: after the pause, one upload is tried. If it succeeds, the breaker closes and every topic's
 *     uploads go on, in order; if it fails, the breaker opens for another pause.</li>
 * </ul>
 * An outage, however long, never fails a writer: what is published before it is uploaded when the store is back. A
 * segment taken by another writer is not a failure here: the store answered, and the writer fails with
 * {@link io.descoped.rawdata.api.RawdataWriterConflictException} as before.
 */
final class AvroCircuitBreaker {

    /** How often a topic whose upload waits for another topic's trial looks again. */
    static final long TRIAL_POLL_NANOS = TimeUnit.SECONDS.toNanos(1);

    private static final System.Logger LOG = System.getLogger(AvroCircuitBreaker.class.getName());

    enum State { CLOSED, OPEN, HALF_OPEN }

    private final int threshold;
    private final long openNanos;
    private final LongSupplier nanoTime;
    private State state = State.CLOSED; // guarded by this
    private int failures; // guarded by this: uploads failed in a row
    private long openUntil; // guarded by this
    private @Nullable Thread trial; // guarded by this: the thread running the half-open trial, or null

    AvroCircuitBreaker(int threshold, long openSeconds) {
        this(threshold, openSeconds, System::nanoTime);
    }

    AvroCircuitBreaker(int threshold, long openSeconds, LongSupplier nanoTime) {
        if (threshold < 1 || openSeconds < 1) {
            throw new IllegalArgumentException("The circuit breaker needs 1 or more failures and seconds: " + threshold
                    + ", " + openSeconds);
        }
        this.threshold = threshold;
        this.openNanos = TimeUnit.SECONDS.toNanos(openSeconds);
        this.nanoTime = nanoTime;
    }

    /**
     * Whether an upload may start now. In the half-open state only one may, the trial, and it must report its outcome
     * with {@link #succeeded()} or {@link #failed()}.
     *
     * @return true if it may start
     */
    synchronized boolean tryStart() {
        if (state == State.OPEN && nanoTime.getAsLong() - openUntil >= 0) {
            state = State.HALF_OPEN;
            trial = null;
        }
        if (state == State.CLOSED) {
            return true;
        }
        if (state == State.HALF_OPEN && trial == null) {
            trial = Thread.currentThread(); // the trial reports its outcome from the thread that runs it
            return true;
        }
        return false;
    }

    /**
     * How long until an upload that {@link #tryStart()} refused should ask again.
     *
     * @return the delay in nanoseconds, at least 1 ms
     */
    synchronized long retryInNanos() {
        long left = state == State.OPEN ? openUntil - nanoTime.getAsLong() : TRIAL_POLL_NANOS;
        return Math.max(TimeUnit.MILLISECONDS.toNanos(1), left);
    }

    /**
     * An upload succeeded, or the store answered it (a taken segment): the breaker closes.
     */
    synchronized void succeeded() {
        if (state != State.CLOSED) {
            LOG.log(System.Logger.Level.INFO, "Uploads succeed again; the circuit breaker is closed");
        }
        state = State.CLOSED;
        failures = 0;
        trial = null;
    }

    /**
     * An upload failed after the store's retries.
     *
     * @param cause what failed, for the log
     */
    synchronized void failed(Throwable cause) {
        if (state == State.OPEN) {
            return; // an upload that started before it opened: the pause already runs
        }
        if (state == State.HALF_OPEN) {
            if (trial != Thread.currentThread()) {
                return; // not the trial: it started before the breaker opened, and the trial decides
            }
            trial = null;
            open();
            LOG.log(System.Logger.Level.WARNING, "The trial upload failed; the circuit breaker stays open for "
                    + TimeUnit.NANOSECONDS.toSeconds(openNanos) + " s: " + cause);
            return;
        }
        if (++failures >= threshold) {
            open();
            LOG.log(System.Logger.Level.WARNING, "Uploads failed " + failures + " times in a row; the circuit breaker is"
                    + " open: no upload for " + TimeUnit.NANOSECONDS.toSeconds(openNanos) + " s, then one is tried."
                    + " Windows stay on the local disk", cause);
        }
    }

    private void open() {
        state = State.OPEN;
        openUntil = nanoTime.getAsLong() + openNanos;
    }

    /**
     * A trial that ended without an outcome (the writer failed for another reason): another upload may be the trial.
     */
    synchronized void abandoned() {
        if (trial == Thread.currentThread()) {
            trial = null;
        }
    }

    /**
     * Whether uploads are held back: open, or half open with the trial not yet succeeded.
     *
     * @return true unless closed
     */
    synchronized boolean isOpen() {
        return state != State.CLOSED;
    }

    synchronized State state() {
        return state;
    }
}

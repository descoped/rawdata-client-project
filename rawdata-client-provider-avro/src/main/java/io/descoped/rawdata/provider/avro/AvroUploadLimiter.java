package io.descoped.rawdata.provider.avro;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * How many uploads of a client may run at once, across its topics: additive increase, multiplicative decrease (AIMD).
 * The limit starts at {@value #START} (or the cap, if lower) and:
 * <ul>
 *     <li>grows by one after a round at the limit: as many successful uploads as the limit, each of which took the last
 *     free place when it started, up to {@code avro-file.upload.max-concurrency}. While uploads keep the limit full,
 *     every upload takes the last place, so that is one more per round. A limit that uploads do not reach does not
 *     grow, so a burst across many topics starts where the limit was earned, and under steady throttling the limit
 *     settles instead of swinging;</li>
 *     <li>halves when an upload is throttled (GCS 429 or 503, S3 503 SlowDown) or times out. Only uploads count: a
 *     consumer's read or a busy metadata entry says nothing about the bucket's upload capacity. A store reports each
 *     attempt of a request, so the limit halves at most once a second: one burst of throttling is one decrease.</li>
 * </ul>
 * Within one topic uploads always run one at a time, in segment order; the limit is about many topics at once.
 */
final class AvroUploadLimiter {

    static final int START = 4;
    private static final long DECREASE_EVERY_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final int cap;
    private final LongSupplier nanoTime;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition free = lock.newCondition(); // signalled when an upload ends
    private int limit; // guarded by lock
    private int running; // guarded by lock
    private int roundSuccesses; // guarded by lock: successful uploads at the limit since the limit last changed
    private long lastDecrease; // guarded by lock
    private boolean decreased; // guarded by lock

    AvroUploadLimiter(int cap) {
        this(cap, System::nanoTime);
    }

    AvroUploadLimiter(int cap, LongSupplier nanoTime) {
        if (cap < 1) {
            throw new IllegalArgumentException("The upload concurrency must be 1 or more: " + cap);
        }
        this.cap = cap;
        this.nanoTime = nanoTime;
        this.limit = Math.min(START, cap);
    }

    /**
     * Waits until another upload may start, and counts it as running.
     *
     * @return true if it took the last free place: it runs at the limit, and its success counts toward a round
     * @throws InterruptedException if interrupted while waiting
     */
    boolean acquire() throws InterruptedException {
        lock.lock();
        try {
            while (running >= limit) {
                free.await();
            }
            return start();
        } finally {
            lock.unlock();
        }
    }

    private boolean start() {
        running++;
        return running == limit;
    }

    /**
     * An upload ended.
     *
     * @param succeeded true if it succeeded
     * @param atLimit   what {@link #acquire()} returned for it
     */
    void release(boolean succeeded, boolean atLimit) {
        lock.lock();
        try {
            running--;
            if (succeeded && atLimit && limit < cap && ++roundSuccesses >= limit) {
                limit++;
                roundSuccesses = 0;
            }
            free.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Waits until another upload may start, as {@link #acquire()}, but an interrupt does not end the wait: it is kept
     * for the caller.
     *
     * @return true if it took the last free place
     */
    boolean acquireUninterruptibly() {
        lock.lock();
        try {
            while (running >= limit) {
                free.awaitUninterruptibly(); // keeps the thread's interrupt flag
            }
            return start();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Creates a segment as one of the uploads that may run at once: waits for a place, and gives it back after,
     * counting a success toward the next round. The writer's background uploads come through here; an interrupt
     * there is the client shutting down.
     *
     * @return what {@link AvroStore#create} returned: false if the segment was taken
     * @throws InterruptedIOException if interrupted while waiting for a place
     * @throws IOException            if the store fails
     */
    boolean create(AvroStore store, String topic, long segment, byte[] content) throws IOException {
        boolean atLimit;
        try {
            atLimit = acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while waiting to upload segment " + segment + " of topic " + topic);
        }
        return createAt(store, topic, segment, content, atLimit);
    }

    /**
     * As {@link #create}, for recovery on the caller's thread: an interrupt flag the caller's thread carries does not
     * end the wait for a place, since a thread with its flag set gets a producer like any other. The flag is kept.
     *
     * @return what {@link AvroStore#create} returned: false if the segment was taken
     * @throws IOException if the store fails
     */
    boolean createUninterruptibly(AvroStore store, String topic, long segment, byte[] content) throws IOException {
        return createAt(store, topic, segment, content, acquireUninterruptibly());
    }

    private boolean createAt(AvroStore store, String topic, long segment, byte[] content, boolean atLimit) throws IOException {
        boolean created = false;
        try {
            created = store.create(topic, segment, content);
            return created;
        } finally {
            release(created, atLimit);
        }
    }

    /**
     * An upload was throttled or timed out: halves the limit, at most once a second.
     */
    void throttled() {
        lock.lock();
        try {
            long now = nanoTime.getAsLong();
            if (decreased && now - lastDecrease < DECREASE_EVERY_NANOS) {
                return;
            }
            decreased = true;
            lastDecrease = now;
            limit = Math.max(1, limit / 2);
            roundSuccesses = 0;
        } finally {
            lock.unlock();
        }
    }

    int limit() {
        lock.lock();
        try {
            return limit;
        } finally {
            lock.unlock();
        }
    }
}

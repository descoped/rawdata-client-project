package io.descoped.rawdata.provider.avro;

import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.api.RawdataClosedException;
import io.descoped.rawdata.api.RawdataConsumer;
import io.descoped.rawdata.api.RawdataCursor;
import io.descoped.rawdata.api.RawdataException;
import io.descoped.rawdata.api.RawdataIds;
import io.descoped.rawdata.api.RawdataMessage;
import io.descoped.rawdata.api.RawdataMetadataClient;
import io.descoped.rawdata.api.RawdataNoSuchPositionException;
import io.descoped.rawdata.api.RawdataProducer;
import io.descoped.rawdata.api.RawdataTopics;
import io.descoped.rawdata.api.RawdataWriterConflictException;
import io.descoped.rawdata.api.spi.IdRange;
import io.descoped.rawdata.api.spi.RawdataLimits;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A client that keeps topics as Avro files in an {@link AvroStore}. A producer buffers on a local disk and uploads one
 * large Avro file, a segment, per upload window ({@link AvroUploadWindow}); its messages are visible to consumers once
 * the window is uploaded. The segments of a topic are numbered without gaps, and a consumer reads a topic segment by
 * segment, polling for the next.
 * <p>
 * Only one process writes a topic. When this client creates its first producer of a topic it reads where the topic
 * ends, after recovering what a crash left; after that it uploads each window as the segment after the last, and the
 * store creates a segment only if it does not exist. If it does, another process wrote the topic: the client fails with
 * {@link RawdataWriterConflictException} and keeps failing to publish to the topic.
 * <p>
 * Closing a producer uploads its topic's open window and waits for the uploads; closing the client does that for
 * every topic. That is how an application shuts down gracefully, for example on SIGTERM.
 * <p>
 * Providers built on this engine, such as {@code filesystem} and {@code gcs}, create it with their store; it owns the
 * store and closes it on {@link #close()}.
 */
public final class AvroRawdataClient implements RawdataClient {

    private static final AtomicInteger THREADS = new AtomicInteger();

    private final AvroStore store;
    private final AvroUploadWindow window;
    private final long pollIntervalMillis;
    private final AvroUploadLimiter limiter;
    private final AvroCircuitBreaker breaker;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Set<Object> open = ConcurrentHashMap.newKeySet(); // producers and consumers
    private final RawdataLimits limits;
    private final Map<String, Tail> tails = new ConcurrentHashMap<>(); // the last segment seen of each topic
    private final Map<String, AvroTopicWriter> writers = new ConcurrentHashMap<>();
    private final Map<String, ReentrantLock> publishLocks = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newCachedThreadPool(
            runnable -> AvroCallerStore.thread(runnable, "rawdata-avro-" + THREADS.incrementAndGet()));
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            runnable -> AvroCallerStore.thread(runnable, "rawdata-avro-window-" + THREADS.incrementAndGet()));

    /**
     * The last segment of a topic and the id of its last message; segment -1 for an empty topic.
     */
    record Tail(long segment, UUID lastId) {
        static final Tail EMPTY = new Tail(-1, RawdataIds.beginningOfTime());
    }

    /**
     * Creates a client on a store.
     *
     * @param store              the store; the client closes it
     * @param window             how producers buffer before they upload
     * @param limits             the limits of a publish
     * @param pollIntervalMillis how often a waiting consumer looks for a new segment, 1 or more
     */
    public AvroRawdataClient(AvroStore store, AvroUploadWindow window, RawdataLimits limits, long pollIntervalMillis) {
        this.store = new AvroCallerStore(Objects.requireNonNull(store, "store"));
        this.window = Objects.requireNonNull(window, "window");
        this.limits = Objects.requireNonNull(limits, "limits");
        if (pollIntervalMillis < 1) {
            throw new IllegalArgumentException("The poll interval must be 1 ms or more: " + pollIntervalMillis);
        }
        this.pollIntervalMillis = pollIntervalMillis;
        this.limiter = new AvroUploadLimiter(window.maxUploadConcurrency());
        this.breaker = new AvroCircuitBreaker(window.breakerFailures(), window.breakerOpenSeconds());
        store.onThrottled(limiter::throttled);
    }

    /**
     * {@inheritDoc}
     * <p>
     * The topic's writer starts here: it takes the topic's buffer folder and uploads what a crash left there before
     * this returns, so {@link #lastMessage} read afterwards holds everything the topic will hold.
     * <p>
     * A writer that failed (a full disk, another disk failure, an {@code Error}) is replaced here: the producers that
     * have it keep failing, and this producer gets a new writer, which uploads the windows the failed one left on
     * disk, as a new client would. A writer that failed because another process writes the topic is never replaced:
     * this producer's publishes fail with {@link io.descoped.rawdata.api.RawdataWriterConflictException} too.
     *
     * @throws RawdataException if the buffer folder is in use by another client, or recovery fails
     * @throws io.descoped.rawdata.api.RawdataWriterConflictException if a window a crash left no longer follows the
     *                                                                topic's end (it is set aside)
     */
    @Override
    public RawdataProducer producer(String topic) {
        String name = checked(topic);
        ReentrantLock lock = publishLock(name);
        AvroTopicWriter writer;
        lock.lock();
        try {
            writer = writer(name);
        } finally {
            lock.unlock();
        }
        AvroRawdataProducer producer = new AvroRawdataProducer(this, name, writer, limits);
        open.add(producer);
        return producer;
    }

    @SuppressWarnings("exports") // @Nullable in the signature; JSpecify is not transitive on purpose
    @Override
    public RawdataConsumer consumer(String topic, @Nullable RawdataCursor cursor) {
        String name = checked(topic);
        if (cursor != null && !(cursor instanceof AvroCursor)) {
            throw new IllegalArgumentException("Not a cursor of an Avro provider: " + cursor.getClass().getName());
        }
        AvroRawdataConsumer consumer = new AvroRawdataConsumer(this, name, (AvroCursor) cursor, pollIntervalMillis);
        open.add(consumer);
        return consumer;
    }

    @Override
    public RawdataCursor cursorOf(String topic, UUID id, boolean inclusive) {
        checked(topic);
        return new AvroCursor(RawdataIds.requireValid(id), inclusive);
    }

    @Override
    public RawdataCursor cursorOf(String topic, String position, boolean inclusive, long approxTimestamp, Duration tolerance) {
        String name = checked(topic);
        Objects.requireNonNull(position, "position");
        IdRange range = IdRange.around(approxTimestamp, tolerance);
        for (long segment = firstSegmentReaching(name, range.from()); ; segment++) {
            @Nullable AvroSegmentReader reader = reader(name, segment);
            if (reader == null) {
                break;
            }
            for (@Nullable RawdataMessage message = next(reader, name, segment); message != null;
                    message = next(reader, name, segment)) {
                UUID id = Objects.requireNonNull(message.id(), "id"); // every stored message has one
                if (RawdataIds.ORDER.compare(id, range.to()) >= 0) {
                    throw new RawdataNoSuchPositionException("Position not found in topic " + name + ": " + position);
                }
                if (RawdataIds.ORDER.compare(id, range.from()) >= 0 && position.equals(message.position())) {
                    return new AvroCursor(id, inclusive);
                }
            }
        }
        throw new RawdataNoSuchPositionException("Position not found in topic " + name + ": " + position);
    }

    @SuppressWarnings("exports") // @Nullable in the signature; JSpecify is not transitive on purpose
    @Override
    public @Nullable RawdataMessage lastMessage(String topic) {
        String name = checked(topic);
        Tail tail = tail(name);
        if (tail.segment() < 0) {
            return null;
        }
        return lastOf(name, tail.segment());
    }

    @Override
    public RawdataMetadataClient metadata(String topic) {
        return new AvroRawdataMetadataClient(this, checked(topic));
    }

    /**
     * Closes the topic's open upload window and waits until every window of the topic sealed until this call is
     * uploaded and visible; windows that other producers of the topic seal afterwards are not waited for. Nothing to
     * do if the client has not published to the topic.
     *
     * @param topic the topic
     * @throws RawdataException if an upload failed (the windows stay on disk), or another process writes the topic
     */
    public void flush(String topic) {
        @Nullable AvroTopicWriter writer = writers.get(checked(topic));
        if (writer != null) {
            writer.flush();
        }
    }

    @Override
    public boolean isClosed() {
        return closed.get();
    }

    /**
     * Closes the client: uploads every open window and waits for the uploads, then closes the producers, consumers
     * and store.
     *
     * @throws RawdataException if an upload failed, or the uploads took longer than
     *                          {@value AvroUploadWindow#CLOSE_TIMEOUT_SECONDS} (one limit for the whole close); the
     *                          client is closed, and the windows not uploaded stay on disk for the next writer of the
     *                          topic
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        @Nullable RuntimeException failed = null; // the first failure is thrown, the others are suppressed in it
        try {
            failed = closeWriters();
            for (Object producerOrConsumer : open) {
                failed = closeOne(producerOrConsumer, failed);
            }
        } finally {
            scheduler.shutdownNow();
            executor.shutdownNow();
            failed = closeOne(store, failed); // whatever failed before: the store's resources are released
        }
        if (failed != null) {
            throw failed;
        }
    }

    /**
     * Closes a producer, a consumer or the store, adding a failure to the ones before.
     */
    private static @Nullable RuntimeException closeOne(Object closeable, @Nullable RuntimeException failed) {
        try {
            if (closeable instanceof AvroRawdataProducer producer) {
                producer.close();
            } else if (closeable instanceof AvroRawdataConsumer consumer) {
                consumer.close();
            } else if (closeable instanceof AvroStore store) {
                store.close();
            }
            return failed;
        } catch (RuntimeException e) {
            return first(failed, e);
        }
    }

    /**
     * Closes every writer within one close timeout for them all.
     *
     * @return the first failure, the others suppressed in it, or null
     */
    private @Nullable RuntimeException closeWriters() {
        @Nullable RuntimeException failed = null;
        long end = System.nanoTime() + closeTimeoutNanos(); // one limit for the whole close, not one per topic
        for (AvroTopicWriter writer : writers.values()) {
            try {
                writer.close(Math.max(0, end - System.nanoTime()));
            } catch (RuntimeException e) {
                failed = first(failed, e);
            }
        }
        writers.clear();
        return failed;
    }

    private static RuntimeException first(@Nullable RuntimeException failed, RuntimeException e) {
        if (failed == null) {
            return e;
        }
        failed.addSuppressed(e);
        return failed;
    }

    // ---- for the producers, consumers and metadata clients

    AvroStore store() {
        return store;
    }

    AvroUploadLimiter limiter() {
        return limiter;
    }

    AvroCircuitBreaker breaker() {
        return breaker;
    }

    ExecutorService executor() {
        return executor;
    }

    ScheduledExecutorService scheduler() {
        return scheduler;
    }

    /**
     * The writer of a topic for a new producer: started when the first producer of the topic is created, and again
     * when the writer before it failed, unless it failed because another process writes the topic. Called with the
     * topic's publish lock held.
     */
    AvroTopicWriter writer(String topic) {
        // Started outside the map's compute: recovery reads and uploads, and must not hold other topics' map entries.
        // The publish lock makes this thread the topic's only starter.
        @Nullable AvroTopicWriter writer = writers.get(topic);
        @Nullable AvroTopicWriter failed = null;
        if (writer != null && !isClosed() && writer.replaceable()) {
            // Its windows stay on disk and its folder is released, so the new writer recovers them, as a new client
            // would. A writer close() found is closed by close() as well, and reports what it left on disk.
            failed = writer;
            writers.remove(topic, failed);
            failed.closeFailed(closeTimeoutNanos());
            writer = null;
        }
        boolean started = false;
        if (writer == null) {
            try {
                checkOpen();
                writer = AvroTopicWriter.start(this, topic, window);
                writers.put(topic, writer);
                started = true;
            } finally {
                if (!started && failed != null) {
                    // The cause lasts (the disk is still full): the failed writer stays the topic's, so flush and
                    // close still report the windows it left, and the next producer tries again.
                    writers.putIfAbsent(topic, failed);
                }
            }
        }
        if (isClosed()) {
            if (started) {
                // close() may have gone over the writers, or cleared them, without this one: close it here (it has no
                // publishes yet, so nothing to wait for; closing it twice is a no-op)
                writers.remove(topic, writer);
                writer.close(closeTimeoutNanos());
            }
            // a writer close() found is closed by close(): closing it here too would run its uploads under the
            // publish lock, and close() would wait for them twice
            throw new RawdataClosedException("client is closed");
        }
        return writer;
    }

    /**
     * A producer closed: uploads its topic's open window and waits, as 2.x did; a failed writer throws its failure.
     *
     * @param writer the producer's writer
     */
    void producerClosed(AvroTopicWriter writer) {
        if (!isClosed()) {
            writer.flush(closeTimeoutNanos());
        }
    }

    private long closeTimeoutNanos() {
        return TimeUnit.SECONDS.toNanos(window.closeTimeoutSeconds());
    }

    ReentrantLock publishLock(String topic) {
        return publishLocks.computeIfAbsent(topic, t -> new ReentrantLock());
    }

    void removed(Object producerOrConsumer) {
        open.remove(producerOrConsumer);
    }

    void checkOpen() {
        if (isClosed()) {
            throw new RawdataClosedException("client is closed");
        }
    }

    /**
     * A segment was uploaded: wakes this client's consumers of the topic, so they need not wait for their next poll.
     */
    void uploaded(String topic, Tail tail) {
        tails.merge(topic, tail, (seen, created) -> seen.segment() >= created.segment() ? seen : created);
        for (Object producerOrConsumer : open) {
            if (producerOrConsumer instanceof AvroRawdataConsumer consumer && consumer.topic().equals(topic)) {
                consumer.wake();
            }
        }
    }

    /**
     * Returns the topic's last segment as it is now, reading the store from the last segment seen.
     */
    Tail tail(String topic) {
        Tail seen = tails.getOrDefault(topic, Tail.EMPTY);
        long last = lastSegment(topic, seen.segment());
        if (last == seen.segment()) {
            return seen;
        }
        Tail tail = new Tail(last, summaryOf(topic, last).lastId());
        tails.merge(topic, tail, (old, now) -> old.segment() >= now.segment() ? old : now);
        return tail;
    }

    /**
     * Opens a segment for reading in ranges.
     *
     * @return the reader, or null if there is no such segment
     */
    @Nullable AvroSegmentReader reader(String topic, long segment) {
        try {
            Optional<AvroStore.Segment> opened = store.open(topic, segment);
            return opened.map(AvroSegmentReader::new).orElse(null);
        } catch (IOException e) {
            throw failure(reading(topic, segment), e);
        }
    }

    /**
     * The next message of a segment being read, or null at its end.
     */
    @Nullable RawdataMessage next(AvroSegmentReader reader, String topic, long segment) {
        try {
            return reader.next();
        } catch (IOException e) {
            throw failure(reading(topic, segment), e);
        }
    }

    /**
     * Opens a segment that exists, as every segment up to the last one seen does.
     */
    AvroSegmentReader existing(String topic, long segment) {
        @Nullable AvroSegmentReader reader = reader(topic, segment);
        if (reader == null) {
            throw new RawdataException("Segment " + segment + " of topic " + topic
                    + " is missing; segments are never removed, so the store was changed by hand");
        }
        return reader;
    }

    /**
     * The summary of a segment that exists, from its header alone.
     */
    AvroSegments.Summary summaryOf(String topic, long segment) {
        try {
            return existing(topic, segment).summary();
        } catch (IOException e) {
            throw failure(reading(topic, segment), e);
        }
    }

    /**
     * The last message of a segment that exists, from its header and last block alone.
     */
    private RawdataMessage lastOf(String topic, long segment) {
        try {
            return existing(topic, segment).lastMessage();
        } catch (IOException e) {
            throw failure(reading(topic, segment), e);
        }
    }

    private static String reading(String topic, long segment) {
        return "Reading segment " + segment + " of topic " + topic;
    }

    /**
     * Returns the first segment whose header's greatest id (the topic's greatest up to and with the segment) is at
     * least the given one: where a reader of the ids from there on starts. The last segment plus one if every message
     * is before the id.
     */
    long firstSegmentReaching(String topic, UUID id) {
        if (RawdataIds.ORDER.compare(id, RawdataIds.beginningOfTime()) <= 0) {
            return 0;
        }
        long low = 0;
        long high = tail(topic).segment() + 1; // the answer is in [low, high]
        while (low < high) {
            long middle = (low + high) >>> 1;
            if (RawdataIds.ORDER.compare(summaryOf(topic, middle).lastId(), id) >= 0) { // headers only
                high = middle;
            } else {
                low = middle + 1;
            }
        }
        return low;
    }

    /**
     * Returns the first segment from the given one on that may hold the message with the given id: its header's
     * lowest id is at or below it. Headers only. -1 if no uploaded segment may hold it.
     */
    long segmentThatMayHold(String topic, UUID id, long from) {
        long last = tail(topic).segment();
        for (long segment = Math.max(from, firstSegmentReaching(topic, id)); segment <= last; segment++) {
            if (RawdataIds.ORDER.compare(summaryOf(topic, segment).firstId(), id) <= 0) {
                return segment;
            }
        }
        return -1;
    }

    /**
     * Finds the last segment of a topic, given one that exists (or -1). Segments are numbered without gaps, so it
     * probes forward in growing steps and then halves the step.
     */
    private long lastSegment(String topic, long known) {
        try {
            if (!store.exists(topic, known + 1)) {
                return known;
            }
            long low = known + 1; // exists
            long step = 1;
            long high; // does not exist
            for (; ; ) {
                long probe = low + step;
                if (!store.exists(topic, probe)) {
                    high = probe;
                    break;
                }
                low = probe;
                step <<= 1;
            }
            while (high - low > 1) {
                long middle = (low + high) >>> 1;
                if (store.exists(topic, middle)) {
                    low = middle;
                } else {
                    high = middle;
                }
            }
            return low;
        } catch (IOException e) {
            throw failure("Finding the last segment of topic " + topic, e);
        }
    }

    RawdataException failure(String what, IOException e) {
        if (isClosed()) {
            return new RawdataClosedException("client is closed");
        }
        return new RawdataException(what + " failed: " + e.getMessage(), e);
    }

    private String checked(String topic) {
        RawdataTopics.requireValid(topic);
        checkOpen();
        return topic;
    }

    @Override
    public String toString() {
        return "AvroRawdataClient{store=" + store + ", closed=" + isClosed() + '}';
    }
}

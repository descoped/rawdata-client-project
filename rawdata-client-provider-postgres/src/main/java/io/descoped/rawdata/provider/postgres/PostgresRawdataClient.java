package io.descoped.rawdata.provider.postgres;

import com.zaxxer.hikari.HikariDataSource;
import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.api.RawdataClosedException;
import io.descoped.rawdata.api.RawdataConsumer;
import io.descoped.rawdata.api.RawdataCursor;
import io.descoped.rawdata.api.RawdataIds;
import io.descoped.rawdata.api.RawdataMessage;
import io.descoped.rawdata.api.RawdataMetadataClient;
import io.descoped.rawdata.api.RawdataNoSuchPositionException;
import io.descoped.rawdata.api.RawdataProducer;
import io.descoped.rawdata.api.RawdataTopics;
import io.descoped.rawdata.api.spi.IdRange;
import io.descoped.rawdata.api.spi.RawdataLimits;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The {@code postgres} provider's client. It owns its connection pool and closes it on {@link #close()}. Its topics are
 * in one schema ({@link PostgresSchema}), each with tables of its own ({@link PostgresTopics}).
 */
final class PostgresRawdataClient implements RawdataClient {

    private static final AtomicInteger THREADS = new AtomicInteger();

    private final HikariDataSource dataSource;
    private final Jdbc jdbc;
    private final PostgresTopics topics;
    private final int prefetchSize;
    private final long pollIntervalMillis;
    private final boolean wakeOnPublish;
    private final RawdataLimits limits;
    private final int lockTimeoutMillis; // 0: a publish waits for the topic lock as long as it is held
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Set<Object> open = ConcurrentHashMap.newKeySet(); // producers and consumers
    private final Map<String, Long> written = new ConcurrentHashMap<>(); // each topic's count of publishes this client left
    // of each topic, the count after a publish whose commit may have been stored, though this client did not hear
    private final Map<String, Long> inDoubt = new ConcurrentHashMap<>();
    private final Map<String, ReentrantLock> publishLocks = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "rawdata-postgres-" + THREADS.incrementAndGet());
        thread.setDaemon(true);
        return thread;
    });

    PostgresRawdataClient(HikariDataSource dataSource, PostgresSchema schema, RawdataLimits limits, int prefetchSize,
                          long pollIntervalMillis, boolean wakeOnPublish, int lockTimeoutMillis) {
        this.limits = limits;
        this.wakeOnPublish = wakeOnPublish;
        this.lockTimeoutMillis = lockTimeoutMillis;
        this.dataSource = dataSource;
        this.jdbc = new Jdbc(dataSource, this::isClosed);
        this.topics = new PostgresTopics(jdbc, schema, lockTimeoutMillis);
        this.prefetchSize = prefetchSize;
        this.pollIntervalMillis = pollIntervalMillis;
    }

    @Override
    public RawdataProducer producer(String topic) {
        PostgresRawdataProducer producer = new PostgresRawdataProducer(this, checked(topic), limits);
        open.add(producer);
        return producer;
    }

    @Override
    public RawdataConsumer consumer(String topic, RawdataCursor cursor) {
        String name = checked(topic);
        if (cursor != null && !(cursor instanceof PostgresCursor)) {
            throw new IllegalArgumentException("Not a cursor of the postgres provider: " + cursor.getClass().getName());
        }
        PostgresRawdataConsumer consumer = new PostgresRawdataConsumer(this, name, (PostgresCursor) cursor, prefetchSize, pollIntervalMillis);
        open.add(consumer);
        return consumer;
    }

    @Override
    public RawdataCursor cursorOf(String topic, UUID id, boolean inclusive) {
        checked(topic);
        return new PostgresCursor(RawdataIds.requireValid(id), inclusive);
    }

    @Override
    public RawdataCursor cursorOf(String topic, String position, boolean inclusive, long approxTimestamp, Duration tolerance) {
        String name = checked(topic);
        Objects.requireNonNull(position, "position");
        IdRange range = IdRange.around(approxTimestamp, tolerance);
        PostgresTopics.Topic found = topics.find(name);
        UUID id = found == null ? null : jdbc.transaction("find a position in topic " + name,
                connection -> PostgresMessages.atPosition(connection, found, position, range.from(), range.to()));
        if (id == null) {
            throw new RawdataNoSuchPositionException("Position not found in topic " + name + ": " + position);
        }
        return new PostgresCursor(id, inclusive);
    }

    @Override
    public RawdataMessage lastMessage(String topic) {
        String name = checked(topic);
        PostgresTopics.Topic found = topics.find(name);
        return found == null ? null
                : jdbc.transaction("read the last message of topic " + name, connection -> PostgresMessages.last(connection, found));
    }

    @Override
    public RawdataMetadataClient metadata(String topic) {
        return new PostgresRawdataMetadataClient(this, checked(topic));
    }

    @Override
    public boolean isClosed() {
        return closed.get();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (Object producerOrConsumer : open) {
            if (producerOrConsumer instanceof PostgresRawdataProducer producer) {
                producer.close();
            } else if (producerOrConsumer instanceof PostgresRawdataConsumer consumer) {
                consumer.close();
            }
        }
        executor.shutdownNow();
        dataSource.close();
    }

    Jdbc jdbc() {
        return jdbc;
    }

    PostgresTopics topics() {
        return topics;
    }

    /**
     * Producers of this client take turns per topic, so they never see each other's publish as another writer's.
     */
    ReentrantLock publishLock(String topic) {
        return publishLocks.computeIfAbsent(topic, t -> new ReentrantLock());
    }

    /**
     * The topic's count of publishes after this client's last publish to it, or null before its first.
     */
    Long written(String topic) {
        return written.get(topic);
    }

    void written(String topic, long count) {
        written.put(topic, count);
        inDoubt.remove(topic);
    }

    /**
     * The topic's count after a publish whose commit failed in a way that may have stored it (the connection dropped
     * as it committed), or null: if the topic's count is this one, this client wrote it.
     */
    Long inDoubt(String topic) {
        return inDoubt.get(topic);
    }

    void inDoubt(String topic, long count) {
        inDoubt.put(topic, count);
    }

    /**
     * After a publish to a topic: wakes this client's waiting consumers of it, so they read at once instead of at the
     * next poll, unless configured off. Never blocks.
     */
    void published(String topic) {
        if (!wakeOnPublish) {
            return;
        }
        for (Object producerOrConsumer : open) {
            if (producerOrConsumer instanceof PostgresRawdataConsumer consumer && consumer.topic().equals(topic)) {
                consumer.wake();
            }
        }
    }

    int lockTimeoutMillis() {
        return lockTimeoutMillis;
    }

    ExecutorService executor() {
        return executor;
    }

    void removed(Object producerOrConsumer) {
        open.remove(producerOrConsumer);
    }

    void checkOpen() {
        if (isClosed()) {
            throw new RawdataClosedException("client is closed");
        }
    }

    private String checked(String topic) {
        RawdataTopics.requireValid(topic);
        checkOpen();
        return topic;
    }
}

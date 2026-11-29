package io.descoped.rawdata.provider.postgres;

import io.descoped.rawdata.api.RawdataIds;
import io.descoped.rawdata.api.RawdataMessage;
import io.descoped.rawdata.api.RawdataWriterConflictException;
import io.descoped.rawdata.api.spi.OrderedRawdataProducer;
import io.descoped.rawdata.api.spi.RawdataLimits;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Publishes a call's messages in one transaction that holds the topic's advisory lock (keyed by the OID of its
 * message table, unique in the database), after creating the topic's tables at its first publish: it reads the
 * topic's greatest id and gives new ids after it; given ids are stored as they are, in any order. Only one process
 * writes a topic: each publish counts itself in the registry, and if the count before it is not the one this client
 * left (after its first publish to the topic), another process published, and the publish fails with
 * {@link RawdataWriterConflictException}, writing nothing. The count finds a writer whatever ids it gave, and a
 * publish whose messages are all stored already counts too.
 * <p>
 * An id is unique within a topic. Publishing a message again is a no-op: a message whose id is already stored, with
 * the same position, ordering fields and content, is not written twice (a writer that recovers repeats its last
 * publish). A different message under a stored id is refused with
 * {@link io.descoped.rawdata.api.RawdataDuplicateIdException}, and nothing of the call is written.
 * <p>
 * A publish whose commit fails as it is sent (the connection drops) may have been stored all the same: its count is
 * kept as in doubt, and finding it at the next publish is not taken for another writer, which a writer that recovers
 * by repeating the publish relies on. The count it found before it becomes the one this client left, so a second
 * failed commit in a row, rolled back, does not fence the writer either.
 * <p>
 * A publish that
 * waited for its turn while its producer or client closed writes nothing and throws
 * {@link io.descoped.rawdata.api.RawdataClosedException}. After a publish, the client's waiting consumers of the topic
 * read again at once, unless {@code rawdata.postgres.consumer.wake-on-publish} is {@code false}.
 */
final class PostgresRawdataProducer extends OrderedRawdataProducer {

    private final PostgresRawdataClient client;

    PostgresRawdataProducer(PostgresRawdataClient client, String topic, RawdataLimits limits) {
        super(topic, limits);
        this.client = client;
    }

    @Override
    protected void write(RawdataMessage[] batch) {
        String topic = topic();
        boolean given = Arrays.stream(batch).anyMatch(message -> message.id() != null);
        ReentrantLock lock = client.publishLock(topic);
        lock.lock();
        try {
            checkOpen(); // closed while this publish waited for its turn: write nothing
            PostgresTopics.Topic tables = client.topics().create(topic);
            long[] before = {-1}; // the topic's count before this publish, once the one-writer check passed
            long[] committing = {-1}; // the topic's count once the work is done and only the commit is left
            long wrote;
            try {
                wrote = client.jdbc().transaction("publish to topic " + topic, connection -> {
                    lockTopic(connection, tables, client.lockTimeoutMillis());
                    long count = countWrite(connection, tables);
                    if (anotherWriter(topic, count - 1)) {
                        throw new RawdataWriterConflictException(topic); // another process published since; rolled back
                    }
                    before[0] = count - 1;
                    UUID stored = PostgresMessages.lastId(connection, tables);
                    List<RawdataMessage> messages = withIds(batch, stored == null ? RawdataIds.beginningOfTime() : stored);
                    // only a given id can be stored already: generated ones follow the topic's greatest id
                    PostgresMessages.insert(connection, tables, given ? PostgresMessages.notStored(connection, tables, messages) : messages);
                    committing[0] = count;
                    return count;
                });
            } catch (RuntimeException e) {
                if (before[0] >= 0) {
                    // the topic's count was this, and only this client wrote since: if this publish was rolled back,
                    // it still is (a commit in doubt before it is settled: it was stored)
                    client.written(topic, before[0]);
                }
                if (committing[0] >= 0) {
                    client.inDoubt(topic, committing[0]); // the commit failed: it may have been stored all the same
                }
                throw e;
            }
            client.written(topic, wrote);
        } finally {
            lock.unlock();
        }
        client.published(topic);
    }

    /**
     * Whether the topic's count of publishes before this one shows another writer: it is neither the count this
     * client left nor the count of a publish whose commit this client did not hear of. Before this client's first
     * publish, there is none.
     */
    private boolean anotherWriter(String topic, long before) {
        Long known = client.written(topic);
        Long inDoubt = client.inDoubt(topic);
        return known != null && known.longValue() != before && (inDoubt == null || inDoubt.longValue() != before);
    }

    private static void lockTopic(Connection connection, PostgresTopics.Topic topic, int timeoutMillis) throws SQLException {
        PostgresSchema.lockTimeout(connection, timeoutMillis);
        try (PreparedStatement lock = connection.prepareStatement("SELECT pg_advisory_xact_lock(?, ?)")) {
            lock.setInt(1, PostgresSchema.TOPIC_LOCK);
            lock.setInt(2, topic.lock());
            lock.execute();
        }
    }

    /**
     * Counts this publish in the registry, in its transaction, and returns the topic's count with it.
     */
    private static long countWrite(Connection connection, PostgresTopics.Topic topic) throws SQLException {
        try (PreparedStatement count = connection.prepareStatement(topic.sql().countWrite)) {
            try (ResultSet rows = count.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    @Override
    protected boolean isClientClosed() {
        return client.isClosed();
    }

    @Override
    protected Executor executor() {
        return client.executor();
    }

    @Override
    protected void closed() {
        client.removed(this);
    }
}

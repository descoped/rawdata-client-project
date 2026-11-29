package io.descoped.rawdata.provider.postgres;

import io.descoped.rawdata.api.RawdataException;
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
 * writes a topic: each publish records its client in the registry as the topic's writer and reads the writer before
 * it. After this client's first publish to the topic, a writer before it that is not this client is another process,
 * whatever ids it gave, and the publish fails with {@link RawdataWriterConflictException}, writing nothing.
 * <p>
 * An id is unique within a topic. Publishing a message again is a no-op: a message whose id is already stored, with
 * the same position, ordering fields and content, is not written twice (a writer that recovers repeats its last
 * publish). A different message under a stored id is refused with
 * {@link io.descoped.rawdata.api.RawdataDuplicateIdException}, and nothing of the call is written.
 * <p>
 * A publish whose commit fails as it is sent (the connection drops) may have been stored all the same, or not: the
 * topic's writer is this client either way, so the next publish goes on, which a writer that recovers by repeating
 * the publish relies on.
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
            try {
                client.jdbc().transaction("publish to topic " + topic, connection -> {
                    lockTopic(connection, tables, client.lockTimeoutMillis());
                    UUID last = claim(connection, tables);
                    if (client.hasWritten(topic) && !client.writer().equals(last)) {
                        throw new RawdataWriterConflictException(topic); // another process published since; rolled back
                    }
                    UUID stored = PostgresMessages.lastId(connection, tables);
                    List<RawdataMessage> messages = withIds(batch, stored == null ? RawdataIds.beginningOfTime() : stored);
                    // only a given id can be stored already: generated ones follow the topic's greatest id
                    PostgresMessages.insert(connection, tables, given ? PostgresMessages.notStored(connection, tables, messages) : messages);
                    return null;
                });
            } catch (RawdataException e) {
                throw client.topics().publishRefused(topic, e);
            }
            client.wrote(topic);
        } finally {
            lock.unlock();
        }
        client.published(topic);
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
     * Records this client as the topic's writer in the registry, in the publish's transaction, and returns the writer
     * before it: null if no client of 3.2 or later has published to the topic yet.
     */
    private UUID claim(Connection connection, PostgresTopics.Topic topic) throws SQLException {
        try (PreparedStatement claim = connection.prepareStatement(topic.sql().claimWriter)) {
            claim.setObject(1, client.writer());
            try (ResultSet rows = claim.executeQuery()) {
                if (!rows.next()) { // nothing in the provider removes it: someone's own SQL did
                    throw new RawdataException("Topic " + topic.name() + " is no longer in the registry of its schema");
                }
                return rows.getObject(1, UUID.class);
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

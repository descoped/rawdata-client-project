package io.descoped.rawdata.provider.postgres;

import io.descoped.rawdata.api.RawdataIds;
import io.descoped.rawdata.api.RawdataMessage;
import io.descoped.rawdata.api.RawdataWriterConflictException;
import io.descoped.rawdata.api.spi.OrderedRawdataProducer;
import io.descoped.rawdata.api.spi.RawdataLimits;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Publishes a call's messages in one transaction that holds the topic's advisory lock (keyed by its number in the
 * registry), after creating the topic's tables at its first publish: it reads the topic's greatest
 * id and gives new ids after it; given ids are stored as they are, in any order. Only one process writes a topic: if
 * the greatest id is not the greatest this client wrote (after its first publish to the topic), another process
 * wrote, and the publish fails with {@link RawdataWriterConflictException}, writing nothing.
 * <p>
 * An id is unique within a topic. Publishing a message again is a no-op: a message whose id is already stored, with
 * the same position, ordering fields and content, is not written twice (a writer that recovers repeats its last
 * publish). A different message under a stored id is refused with
 * {@link io.descoped.rawdata.api.RawdataDuplicateIdException}, and nothing of the call is written. A message repeated
 * is already at or below the topic's greatest id, so the one-writer check is not changed.
 * <p>
 * A publish whose commit fails as it is sent (the connection drops) may have been stored all the same: its greatest
 * id is kept as in doubt, and the topic ending with it is not taken for another writer at the next publish, which a
 * writer that recovers by repeating the publish relies on. The topic's end it saw under the lock becomes the one
 * this client wrote last, so a second failed commit in a row, rolled back, does not fence the writer either.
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
            UUID[] seen = new UUID[1]; // the topic's end under the lock, once the one-writer check passed
            UUID[] committing = new UUID[1]; // the greatest id once the work is done and only the commit is left
            UUID wrote;
            try {
                wrote = client.jdbc().transaction("publish to topic " + topic, connection -> {
                    lockTopic(connection, tables, client.lockTimeoutMillis());
                    UUID stored = PostgresMessages.lastId(connection, tables);
                    UUID last = stored == null ? RawdataIds.beginningOfTime() : stored;
                    if (anotherWriter(topic, last)) {
                        throw new RawdataWriterConflictException(topic); // another process published since; rolled back
                    }
                    seen[0] = last;
                    List<RawdataMessage> messages = withIds(batch, last);
                    // only a given id can be stored already: generated ones follow the topic's greatest id
                    PostgresMessages.insert(connection, tables, given ? PostgresMessages.notStored(connection, tables, messages) : messages);
                    committing[0] = greatest(last, messages);
                    return committing[0];
                });
            } catch (RuntimeException e) {
                if (seen[0] != null) {
                    // the topic ended here, and only this client wrote since: if this publish was rolled back, it
                    // still ends here (a commit in doubt before it is settled: it was stored)
                    client.written(topic, seen[0]);
                }
                if (committing[0] != null) {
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
     * Whether the topic's greatest id shows another writer: it is neither the last this client wrote nor the last of
     * a publish whose commit this client did not hear of. Before this client's first publish, there is none.
     */
    private boolean anotherWriter(String topic, UUID last) {
        UUID known = client.written(topic);
        return known != null && !known.equals(last) && !last.equals(client.inDoubt(topic));
    }

    private static void lockTopic(Connection connection, PostgresTopics.Topic topic, int timeoutMillis) throws SQLException {
        PostgresSchema.lockTimeout(connection, timeoutMillis);
        try (PreparedStatement lock = connection.prepareStatement("SELECT pg_advisory_xact_lock(?, ?)")) {
            lock.setInt(1, PostgresSchema.TOPIC_LOCK);
            lock.setInt(2, topic.n());
            lock.execute();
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

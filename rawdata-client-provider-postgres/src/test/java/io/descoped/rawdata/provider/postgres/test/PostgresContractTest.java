package io.descoped.rawdata.provider.postgres.test;

import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.tck.RawdataClientContractTest;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * The provider contract on PostgreSQL 18.
 */
class PostgresContractTest extends RawdataClientContractTest {

    /**
     * The advisory lock class of a topic, as PostgresSchema.TOPIC_LOCK.
     */
    private static final int TOPIC_LOCK = 0x52445044;

    @Override
    protected Map<String, String> configuration() {
        return Postgres18.configuration();
    }

    @Override
    protected Map<String, String> missingStoreConfiguration() {
        Map<String, String> configuration = Postgres18.configuration();
        configuration.put("postgres.driver.database", "no_such_database");
        return configuration;
    }

    /**
     * Holds the topic's advisory lock from a connection of its own, as another transaction would: a publish waits for
     * it in the database.
     */
    @Override
    protected PublishHold holdPublishes(RawdataClient client, String topic) throws Exception {
        int key; // the second key of the topic's publish lock: the OID of its message table
        String schema = configuration().getOrDefault("postgres.schema", "public");
        try (Connection connection = Postgres18.connect();
             PreparedStatement select = connection.prepareStatement("SELECT ('" + schema + ".rawdata_' || n || '_message')::regclass::oid"
                     + " FROM " + schema + ".rawdata_topic WHERE topic = ?")) {
            select.setString(1, topic);
            try (ResultSet rows = select.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalStateException("topic " + topic + " is not in the registry");
                }
                key = (int) rows.getLong(1);
            }
        }
        Connection holder = Postgres18.connect();
        holder.setAutoCommit(false);
        try (PreparedStatement lock = holder.prepareStatement("SELECT pg_advisory_xact_lock(?, ?)")) {
            lock.setInt(1, TOPIC_LOCK);
            lock.setInt(2, key);
            lock.execute();
        }
        return new PublishHold() {
            @Override
            public void awaitWaiting() throws Exception {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                while (!waiting(key)) {
                    if (System.nanoTime() > deadline) {
                        throw new IllegalStateException("no publish waits for the topic lock");
                    }
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
                }
            }

            @Override
            public void close() {
                try (holder) {
                    holder.commit();
                } catch (SQLException e) {
                    throw new IllegalStateException("Releasing the topic lock failed", e);
                }
            }
        };
    }

    private static boolean waiting(int key) throws Exception {
        try (Connection connection = Postgres18.connect();
             PreparedStatement select = connection.prepareStatement("SELECT count(*) FROM pg_locks l"
                     + " JOIN pg_stat_activity a ON a.pid = l.pid WHERE l.locktype = 'advisory' AND l.classid = ?"
                     + " AND l.objid = ? AND NOT l.granted AND a.application_name = 'rawdata-postgres'"
                     + " AND l.database = (SELECT oid FROM pg_database WHERE datname = current_database())")) {
            select.setInt(1, TOPIC_LOCK);
            select.setInt(2, key);
            try (ResultSet rows = select.executeQuery()) {
                rows.next();
                return rows.getLong(1) > 0;
            }
        }
    }
}

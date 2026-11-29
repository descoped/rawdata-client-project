package io.descoped.rawdata.provider.postgres;

import io.descoped.rawdata.api.RawdataException;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The topics of a schema: finds a topic in the registry and creates it, with its tables, at its first write. A topic
 * found is remembered for the life of the client (nothing is ever dropped). A topic that is not in the registry has
 * no tables and reads as empty; reading never creates one, so a role that may only read never needs CREATE.
 */
final class PostgresTopics {

    /**
     * A topic, its number and its SQL.
     *
     * @param name the topic
     * @param n    its number in the registry, which names its tables
     * @param lock the second key of its publish lock: the OID of its message table, unique in the database
     * @param sql  the statements on its tables
     */
    record Topic(String name, int n, int lock, PostgresTopicSql sql) {

        /**
         * Remembers this topic, found or created and committed, for the life of the client.
         */
        Topic remember(Map<String, Topic> known) {
            Topic first = known.putIfAbsent(name, this);
            return first != null ? first : this;
        }
    }

    private final Jdbc jdbc;
    private final PostgresSchema schema;
    private final Map<String, Topic> known = new ConcurrentHashMap<>();
    private final int lockTimeoutMillis;

    /**
     * @param lockTimeoutMillis how long creating a topic waits for the creation lock, or another lock it needs, as a
     *                          publish waits for the topic's lock; 0 to wait as long as the holder does
     */
    PostgresTopics(Jdbc jdbc, PostgresSchema schema, int lockTimeoutMillis) {
        this.jdbc = jdbc;
        this.schema = schema;
        this.lockTimeoutMillis = lockTimeoutMillis;
    }

    /**
     * The topic, or null if it has not been written yet.
     */
    Topic find(String topic) {
        Topic found = known.get(topic);
        if (found != null) {
            return found;
        }
        return jdbc.transaction("find topic " + topic, connection -> find(connection, topic));
    }

    /**
     * The topic, created with its tables, in one transaction, if it does not exist yet.
     *
     * @throws RawdataException if the role may not create tables in the schema, or the database fails
     */
    Topic create(String topic) {
        Topic found = find(topic);
        if (found != null) {
            return found;
        }
        try {
            return jdbc.transaction("create topic " + topic, connection -> {
                PostgresSchema.lockTimeout(connection, lockTimeoutMillis);
                PostgresSchema.lock(connection, schema.name() + "." + topic);
                Topic other = find(connection, topic); // another client may have created it while this one waited
                return other != null ? other : createIn(connection, topic);
            }).remember(known);
        } catch (RawdataException e) {
            if (e.getCause() instanceof SQLException sql && "42501".equals(sql.getSQLState())) {
                throw new RawdataException("PostgreSQL role may not create topic " + topic + " in schema '" + schema.name()
                        + "' (" + sql.getMessage() + "); a writer needs: GRANT USAGE, CREATE ON SCHEMA " + schema.name()
                        + " TO <role>, and, if another role owns the registry: GRANT SELECT, INSERT, UPDATE ON "
                        + schema.table("rawdata_topic") + " TO <role>", e);
            }
            throw e;
        }
    }

    /**
     * A publish the database refused for want of a privilege ({@code 42501}), as a failure that names the grants a
     * writer needs where another role owns the registry or the topic's tables; any other failure as it is.
     */
    RawdataException publishRefused(String topic, RawdataException failure) {
        if (failure.getCause() instanceof SQLException sql && "42501".equals(sql.getSQLState())) {
            return new RawdataException("PostgreSQL role may not publish to topic " + topic + " in schema '" + schema.name()
                    + "' (" + sql.getMessage() + "); where another role owns them, a writer needs: GRANT SELECT, INSERT, UPDATE ON "
                    + schema.table("rawdata_topic") + " TO <role>, and SELECT, INSERT on the topic's tables", failure);
        }
        return failure;
    }

    /**
     * Registers a topic and creates its tables in the caller's transaction, which holds the topic's creation lock
     * ({@link PostgresSchema#lock(Connection, String)}) and has found it missing. The topic is not remembered: the
     * caller's transaction may still roll back.
     */
    Topic createIn(Connection connection, String topic) throws SQLException {
        int n;
        try (PreparedStatement insert = connection.prepareStatement(schema.insertTopic())) {
            insert.setString(1, topic);
            try (ResultSet rows = insert.executeQuery()) {
                rows.next();
                n = rows.getInt(1);
            }
        }
        PostgresTopicSql sql = new PostgresTopicSql(schema, n);
        try (Statement statement = connection.createStatement()) {
            for (String ddl : sql.create) {
                statement.addBatch(ddl);
            }
            statement.executeBatch();
        }
        return topic(connection, topic, n, sql);
    }

    /**
     * Whether a topic is in the registry, read in the caller's transaction.
     */
    boolean registered(Connection connection, String topic) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(schema.findTopic())) {
            select.setString(1, topic);
            try (ResultSet rows = select.executeQuery()) {
                return rows.next();
            }
        }
    }

    private Topic find(Connection connection, String topic) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(schema.findTopic())) {
            select.setString(1, topic);
            try (ResultSet rows = select.executeQuery()) {
                if (!rows.next()) {
                    return null;
                }
                int n = rows.getInt(1);
                return topic(connection, topic, n, new PostgresTopicSql(schema, n)).remember(known);
            }
        }
    }

    /**
     * The topic, with the OID of its message table, which never changes: nothing is ever dropped.
     */
    private static Topic topic(Connection connection, String topic, int n, PostgresTopicSql sql) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("SELECT ?::text::regclass::oid")) {
            select.setString(1, sql.message);
            try (ResultSet rows = select.executeQuery()) {
                rows.next();
                return new Topic(topic, n, (int) rows.getLong(1), sql); // an oid is unsigned 32 bits: kept as its bits
            }
        }
    }
}

package io.descoped.rawdata.provider.postgres;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.api.RawdataConsumer;
import io.descoped.rawdata.api.RawdataException;
import io.descoped.rawdata.api.RawdataIds;
import io.descoped.rawdata.api.RawdataMessage;
import io.descoped.rawdata.api.RawdataProducer;
import io.descoped.rawdata.api.RawdataWriterConflictException;
import io.descoped.rawdata.provider.postgres.test.Postgres18;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class PostgresPublishTest {

    /**
     * A pool whose next commit is stored, but whose answer is lost, as when the connection drops as it commits; or
     * whose next commit is rolled back, as when the connection drops before the commit reaches the server.
     */
    static final class LostCommitAnswer extends HikariDataSource {

        volatile boolean loseNext;
        volatile boolean failNext;

        LostCommitAnswer(HikariConfig config) {
            super(config);
        }

        @Override
        public Connection getConnection() throws SQLException {
            Connection real = super.getConnection();
            return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, arguments) -> {
                        try {
                            if (method.getName().equals("commit") && failNext) {
                                failNext = false;
                                real.rollback();
                                throw new SQLException("test: the connection dropped before the commit", "08006");
                            }
                            Object result = method.invoke(real, arguments);
                            if (method.getName().equals("commit") && loseNext) {
                                loseNext = false;
                                throw new SQLException("test: the connection dropped as it committed", "08006");
                            }
                            return result;
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }
    }

    /**
     * A publish whose commit was stored, though the client heard a failure, is not taken for another writer: the
     * next publish goes on after it, and repeating the publish, as a writer that recovers does, stores nothing twice.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aCommitStoredThoughItsAnswerWasLostIsNotAnotherWriter() throws Exception {
        LostCommitAnswer[] pool = new LostCommitAnswer[1];
        PostgresRawdataClientInitializer initializer = new PostgresRawdataClientInitializer(config -> {
            pool[0] = new LostCommitAnswer(config);
            return pool[0];
        });
        try (RawdataClient client = initializer.initialize(Postgres18.configurationInNewSchema());
             RawdataProducer producer = client.producer("t")) {
            producer.publish(message("a"));
            RawdataMessage b = RawdataMessage.builder().id(RawdataIds.generate()).position("b")
                    .put("v", "b".getBytes(StandardCharsets.UTF_8)).build();
            pool[0].loseNext = true;
            assertThrows(RawdataException.class, () -> producer.publish(b), "the client heard a failure");
            producer.publish(b); // the writer repeats it: stored already, a no-op, not another writer
            producer.publish(message("c")); // and goes on after it
            assertEquals(List.of("a", "b", "c"), positions(client));
        }
    }

    /**
     * Two failed commits in a row, the first stored and the second rolled back, do not fence the writer: the second
     * saw the first's messages under the lock, so the topic ending there is this client's own end.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aRolledBackCommitAfterOneInDoubtIsNotAnotherWriter() throws Exception {
        LostCommitAnswer[] pool = new LostCommitAnswer[1];
        PostgresRawdataClientInitializer initializer = new PostgresRawdataClientInitializer(config -> {
            pool[0] = new LostCommitAnswer(config);
            return pool[0];
        });
        try (RawdataClient client = initializer.initialize(Postgres18.configurationInNewSchema());
             RawdataProducer producer = client.producer("t")) {
            producer.publish(message("a"));
            RawdataMessage b = message("b");
            pool[0].loseNext = true;
            assertThrows(RawdataException.class, () -> producer.publish(b), "stored, though the client heard a failure");
            RawdataMessage c = message("c");
            pool[0].failNext = true;
            assertThrows(RawdataException.class, () -> producer.publish(c), "rolled back");
            producer.publish(message("d")); // not another writer
            assertEquals(List.of("a", "b", "d"), positions(client));
        }
    }

    /**
     * A failed commit does not hide another writer: after this client's commit fails and is rolled back, a publish
     * by another process is still found at this client's next publish.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aRolledBackCommitDoesNotHideAnotherWriter() throws Exception {
        LostCommitAnswer[] pool = new LostCommitAnswer[1];
        PostgresRawdataClientInitializer initializer = new PostgresRawdataClientInitializer(config -> {
            pool[0] = new LostCommitAnswer(config);
            return pool[0];
        });
        Map<String, String> configuration = Postgres18.configurationInNewSchema();
        try (RawdataClient client = initializer.initialize(configuration);
             RawdataProducer producer = client.producer("t");
             RawdataClient other = RawdataClient.create(configuration)) {
            producer.publish(message("a"));
            RawdataMessage b = message("b");
            pool[0].failNext = true;
            assertThrows(RawdataException.class, () -> producer.publish(b), "rolled back");
            other.producer("t").publish(message("x")); // another process
            RawdataMessage c = message("c");
            assertThrows(RawdataWriterConflictException.class, () -> producer.publish(c));
            assertEquals(List.of("a", "x"), positions(other));
        }
    }

    /**
     * The lock timeout also bounds a first publish's wait for the topic's creation lock: while another session holds
     * it, the publish fails within the timeout, writing nothing, instead of waiting as long as the holder.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void theLockTimeoutBoundsCreatingTheTopic() throws Exception {
        Map<String, String> configuration = Postgres18.configurationInNewSchema();
        configuration.put("rawdata.postgres.publish.lock-timeout-ms", "200");
        String schema = configuration.get("postgres.schema");
        try (RawdataClient client = RawdataClient.create(configuration);
             RawdataProducer producer = client.producer("t");
             Connection holder = Postgres18.connect()) {
            holder.setAutoCommit(false);
            PostgresSchema.lock(holder, schema + ".t"); // another client creating the topic
            long started = System.nanoTime();
            RawdataMessage a = message("a");
            RawdataException failed = assertThrows(RawdataException.class, () -> producer.publish(a));
            assertTrue(failed.getCause() instanceof SQLException sql && "55P03".equals(sql.getSQLState()), String.valueOf(failed));
            assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) < 10, "within the timeout");
            holder.rollback();
            producer.publish(message("a"));
            assertEquals(List.of("a"), positions(client));
        }
    }

    /**
     * The publish lock is a topic's own: while a publish to topic 1 of one schema waits inside its transaction, a
     * publish to topic 1 of another schema in the same database goes ahead, within its lock timeout.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void topicsWithTheSameNumberInTwoSchemasDoNotShareTheLock() throws Exception {
        Map<String, String> slow = Postgres18.configurationInNewSchema();
        Map<String, String> other = Postgres18.configurationInNewSchema();
        other.put("rawdata.postgres.publish.lock-timeout-ms", "500");
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (RawdataClient a = RawdataClient.create(slow);
             RawdataClient b = RawdataClient.create(other);
             Connection holder = Postgres18.connect();
             Connection watcher = Postgres18.connect()) {
            a.producer("t").publish(message("a"));
            b.producer("t").publish(message("a"));
            holder.setAutoCommit(false);
            try (Statement statement = holder.createStatement()) {
                // a publish to the slow schema's topic 1 holds its lock and waits at its insert
                statement.execute("LOCK TABLE \"" + slow.get("postgres.schema") + "\".rawdata_1_message IN EXCLUSIVE MODE");
            }
            Future<?> waiting = executor.submit(() -> a.producer("t").publish(message("b")));
            awaitInsertWaitingForALock(watcher);
            b.producer("t").publish(message("b")); // not held up by the other schema's publish
            assertEquals(List.of("a", "b"), positions(b));
            holder.rollback();
            waiting.get(30, TimeUnit.SECONDS);
            assertEquals(List.of("a", "b"), positions(a));
        } finally {
            executor.shutdownNow();
        }
    }

    private static void awaitInsertWaitingForALock(Connection watcher) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        try (PreparedStatement waiting = watcher.prepareStatement("SELECT count(*) FROM pg_stat_activity"
                + " WHERE wait_event_type = 'Lock' AND query LIKE 'INSERT INTO%'")) {
            while (System.nanoTime() < end) {
                try (ResultSet rows = waiting.executeQuery()) {
                    rows.next();
                    if (rows.getInt(1) > 0) {
                        return;
                    }
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10)); // not back to back against the server
            }
        }
        throw new AssertionError("the publish never waited at its insert");
    }

    private static List<String> positions(RawdataClient client) throws Exception {
        List<String> positions = new ArrayList<>();
        try (RawdataConsumer consumer = client.consumer("t")) {
            for (RawdataMessage message; (message = consumer.receive(1, TimeUnit.SECONDS)) != null; ) {
                positions.add(message.position());
            }
        }
        return positions;
    }

    private static RawdataMessage message(String position) {
        return RawdataMessage.builder().position(position).put("v", position.getBytes(StandardCharsets.UTF_8)).build();
    }
}

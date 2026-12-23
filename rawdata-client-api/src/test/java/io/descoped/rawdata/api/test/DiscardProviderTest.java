package io.descoped.rawdata.api.test;

import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.api.RawdataClosedException;
import io.descoped.rawdata.api.RawdataConsumer;
import io.descoped.rawdata.api.RawdataIds;
import io.descoped.rawdata.api.RawdataMessage;
import io.descoped.rawdata.api.RawdataMetadataClient;
import io.descoped.rawdata.api.RawdataNoSuchPositionException;
import io.descoped.rawdata.api.RawdataProducer;
import io.descoped.rawdata.api.spi.RawdataLimits;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiscardProviderTest {

    RawdataClient client;

    @BeforeEach
    void create() {
        client = RawdataClient.create(Map.of(RawdataClient.PROVIDER_KEY, "discard"));
    }

    @AfterEach
    void close() {
        client.close();
    }

    @Test
    void everythingIsAcceptedAndNothingKept() throws Exception {
        try (RawdataProducer producer = client.producer("the-topic")) {
            producer.publish(RawdataMessage.builder().position("p1").put("k", new byte[1]).build());
            producer.publishAsync(RawdataMessage.builder().position("p2").build()).get(5, TimeUnit.SECONDS);
            RawdataMessage tooLong = RawdataMessage.builder().position("p".repeat(RawdataLimits.DEFAULT_MAX_POSITION_BYTES + 1)).build();
            assertThrows(IllegalArgumentException.class, () -> producer.publish(tooLong), "refused as in every provider");
            assertEquals("the-topic", producer.topic());
        }
        assertNull(client.lastMessage("the-topic"));
        assertNotNull(client.cursorOf("the-topic", RawdataIds.generate(), true));
        assertThrows(RawdataNoSuchPositionException.class, () -> client.cursorOf("the-topic", "p1", true, 0, Duration.ZERO));
        Duration negative = Duration.ofMillis(-1);
        assertThrows(IllegalArgumentException.class, () -> client.cursorOf("the-topic", "p1", true, 0, negative));
        try (RawdataConsumer consumer = client.consumer("the-topic")) {
            assertNull(consumer.receive(50, TimeUnit.MILLISECONDS));
            consumer.seek(123);
            assertFalse(consumer.receiveAsync().isDone());
        }
        RawdataMetadataClient metadata = client.metadata("the-topic");
        metadata.put("k", new byte[]{1});
        assertEquals(Set.of(), metadata.keys());
        assertNull(metadata.get("k"));
    }

    @Test
    void receiveWaitsOutTheTimeoutAndCloseWakesIt() throws Exception {
        RawdataConsumer consumer = client.consumer("the-topic");
        long start = System.nanoTime();
        assertNull(consumer.receive(150, TimeUnit.MILLISECONDS));
        assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(140));
        CompletableFuture<Exception> waiting = receiveInTheBackground(consumer);
        consumer.close();
        assertTrue(waiting.get(30, TimeUnit.SECONDS) instanceof RawdataClosedException);
    }

    @Test
    void closingTheConsumerOrTheClientFailsPendingReceiveAsync() {
        RawdataConsumer consumer = client.consumer("the-topic");
        CompletableFuture<RawdataMessage> first = consumer.receiveAsync();
        consumer.close();
        ExecutionException failure = assertThrows(ExecutionException.class, () -> first.get(5, TimeUnit.SECONDS));
        assertTrue(failure.getCause() instanceof RawdataClosedException);

        RawdataConsumer other = client.consumer("the-topic");
        CompletableFuture<RawdataMessage> second = other.receiveAsync();
        client.close();
        failure = assertThrows(ExecutionException.class, () -> second.get(5, TimeUnit.SECONDS));
        assertTrue(failure.getCause() instanceof RawdataClosedException);
        assertTrue(other.isClosed());
    }

    @Test
    void closingTheClientWakesAWaitingReceive() throws Exception {
        RawdataConsumer consumer = client.consumer("the-topic");
        CompletableFuture<Exception> waiting = receiveInTheBackground(consumer);
        long closedAt = System.nanoTime();
        client.close();
        assertTrue(waiting.get(30, TimeUnit.SECONDS) instanceof RawdataClosedException);
        assertTrue(System.nanoTime() - closedAt < TimeUnit.SECONDS.toNanos(10), "receive must wake on client close");
    }

    /**
     * Starts a receive of a minute on a thread of its own and returns once the receive waits, so that a close is
     * known to wake a waiting receive and not to refuse one that had not started. The future gets what the receive
     * threw, or null if it returned.
     */
    private static CompletableFuture<Exception> receiveInTheBackground(RawdataConsumer consumer) {
        CompletableFuture<Exception> outcome = new CompletableFuture<>();
        Thread receiver = new Thread(() -> {
            try {
                consumer.receive(60, TimeUnit.SECONDS);
                outcome.complete(null);
            } catch (InterruptedException | RuntimeException e) {
                outcome.complete(e);
            }
        }, "receiver");
        receiver.setDaemon(true);
        receiver.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (receiver.getState() != Thread.State.TIMED_WAITING) {
            assertTrue(!outcome.isDone() && System.nanoTime() < deadline, "the receive never started waiting: " + receiver.getState() + ", " + outcome.getNow(null));
            Thread.onSpinWait();
        }
        return outcome;
    }

    @Test
    void topicNamesAndClosedStateAreChecked() {
        assertThrows(IllegalArgumentException.class, () -> client.producer("../x"));
        RawdataProducer producer = client.producer("t");
        client.close();
        assertTrue(producer.isClosed());
        RawdataMessage message = RawdataMessage.builder().position("p").build();
        assertThrows(RawdataClosedException.class, () -> producer.publish(message));
        assertThrows(RawdataClosedException.class, () -> client.producer("t"));
        assertThrows(RawdataClosedException.class, () -> client.lastMessage("t"));
    }
}

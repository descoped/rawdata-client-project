package io.descoped.rawdata.api.test;

import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.api.RawdataConsumer;
import io.descoped.rawdata.api.RawdataMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The {@code memory} provider's internals, which the TCK cannot see: how soon a waiting receive wakes.
 */
@Timeout(60)
class MemoryProviderTest {

    /**
     * A seek wakes a receive that waits at the end of the topic: it reads at the new position at once, long before
     * its own timeout.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aSeekWakesAWaitingReceive() throws Exception {
        try (RawdataClient client = RawdataClient.create(Map.of(RawdataClient.PROVIDER_KEY, "memory"));
             RawdataConsumer consumer = client.consumer("t")) {
            client.producer("t").publish(RawdataMessage.builder().position("a").put("v", "a".getBytes(StandardCharsets.UTF_8)).build());
            assertEquals("a", consumer.receive(10, TimeUnit.SECONDS).position());
            AtomicReference<Object> received = new AtomicReference<>();
            Thread receiving = new Thread(() -> {
                try {
                    received.set(consumer.receive(50, TimeUnit.SECONDS).position()); // at the end: waits
                } catch (Throwable e) { // NOSONAR: the test thread's outcome, checked below
                    received.set(e);
                }
            });
            receiving.start();
            awaitWaiting(receiving);
            consumer.seek(0);
            receiving.join(TimeUnit.SECONDS.toMillis(10)); // far less than the receive's own timeout
            assertFalse(receiving.isAlive(), "the seek woke the receive");
            assertEquals("a", received.get());
        }
    }

    private static void awaitWaiting(Thread thread) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.getState() != Thread.State.WAITING && thread.getState() != Thread.State.TIMED_WAITING) {
            if (!thread.isAlive() || System.nanoTime() > end) {
                throw new AssertionError("the receive never waited: " + thread.getState());
            }
            thread.join(10); // returns at once if the thread ends
        }
    }
}

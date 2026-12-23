package io.descoped.rawdata.tck;

import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.api.RawdataClosedException;
import io.descoped.rawdata.api.RawdataConsumer;
import io.descoped.rawdata.api.RawdataCopy;
import io.descoped.rawdata.api.RawdataCursor;
import io.descoped.rawdata.api.RawdataDuplicateIdException;
import io.descoped.rawdata.api.RawdataException;
import io.descoped.rawdata.api.RawdataIds;
import io.descoped.rawdata.api.RawdataMessage;
import io.descoped.rawdata.api.RawdataMetadataClient;
import io.descoped.rawdata.api.RawdataNoSuchPositionException;
import io.descoped.rawdata.api.RawdataProducer;
import io.descoped.rawdata.api.RawdataWriterConflictException;
import io.descoped.rawdata.api.spi.RawdataLimits;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.jspecify.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The contract every {@link RawdataClient} provider keeps, as JUnit tests. A provider's test extends this class and
 * says how to configure a client; every test gets a fresh client and its own topic, so tests do not see each other's
 * messages even when the provider keeps data between clients.
 * <p>
 * A provider is compliant when it passes these tests unchanged: an application can then swap it for another. A
 * provider's own tests only add what the API cannot see (its SQL, its files or objects, its configuration). Only one
 * process writes a topic; tests with a second client on the same store play another process.
 */
@Timeout(60)
public abstract class RawdataClientContractTest {

    /**
     * The client under test, created before each test and closed after it.
     */
    protected RawdataClient client;

    /**
     * The topic of the current test, unique per test.
     */
    protected String topic;

    /**
     * Creates the test; subclasses are instantiated by JUnit.
     */
    protected RawdataClientContractTest() {
    }

    /**
     * The configuration of the provider under test, including {@link RawdataClient#PROVIDER_KEY}. Each call stands
     * for another process on the same store: a provider with local state, such as the upload window's buffer folder,
     * gives each call its own.
     *
     * @return the configuration
     */
    protected abstract Map<String, String> configuration();

    /**
     * Whether two clients made from {@link #configuration()} share a store, as two processes on one database, folder
     * or bucket do. True for every provider that keeps data outside the client; the tests with a second client are
     * skipped where it is false.
     *
     * @return true if clients share the store
     */
    protected boolean clientsShareTheStore() {
        return true;
    }

    /**
     * A configuration of the provider whose store does not exist, for example a missing bucket, database or folder.
     * Every provider answers: null only if it has no store that can be missing ({@code memory}), and then the
     * missing-store test is skipped; a provider cannot pass by leaving this out.
     *
     * @return the configuration, or null
     */
    protected abstract @Nullable Map<String, String> missingStoreConfiguration();

    /**
     * Holds the topic's publishes in place, so that a test can close a producer or the client while a publish waits:
     * a publish of the topic that starts while the hold is open waits until it is closed. Every provider answers:
     * null only if its publish waits on nothing outside the client that a test can hold (it writes to memory or to a
     * local file), and then the two tests that need it are skipped.
     *
     * @param client the client whose publishes are held; the topic has been created with a metadata entry
     * @param topic  the topic
     * @return the hold, or null
     * @throws Exception if the hold cannot be taken
     */
    protected abstract @Nullable PublishHold holdPublishes(RawdataClient client, String topic) throws Exception;

    /**
     * A hold on a topic's publishes, from {@link #holdPublishes}.
     */
    protected interface PublishHold extends AutoCloseable {

        /**
         * Waits until a publish waits behind the hold.
         *
         * @throws Exception if none does in time
         */
        void awaitWaiting() throws Exception;

        /**
         * Releases the hold: the waiting publish goes on.
         *
         * @throws RuntimeException if releasing fails
         */
        @Override
        void close();
    }

    /**
     * Waits until what a client has published to a topic is visible to consumers and durable. A provider that buffers
     * (the Avro engine's upload window) closes the topic's open window and waits for its upload; a provider whose
     * publish is visible when it returns needs nothing, which is the default. A failure of a buffered publish, such
     * as {@link RawdataWriterConflictException}, is thrown here.
     *
     * @param client the client that published
     * @param topic  the topic
     */
    protected void awaitPublished(RawdataClient client, String topic) {
        // visible when publish returns
    }

    /**
     * The configuration of a process that is about to crash: it must keep what it publishes to itself until the crash,
     * so that the restarted process finds it where the crash left it. {@link #configuration()} by default; a provider
     * that uploads in the background on a timer gives one whose timer does not fire during the test.
     *
     * @return the configuration of the crashing process
     */
    protected Map<String, String> crashingConfiguration() {
        return configuration();
    }

    /**
     * The configuration of the process that starts after a crash of the process configured with {@code crashed},
     * whose client is left unclosed. A provider with no local state gives {@link #configuration()}, the default. A
     * provider with local state gives a new one with a copy of what the crashed process left on its disk (the upload
     * window's buffer folder), as a process restarted on the same disk finds it.
     *
     * @param crashed the configuration of the crashed process
     * @return the configuration of the restarted process
     */
    protected Map<String, String> afterCrash(Map<String, String> crashed) {
        return configuration();
    }

    /**
     * Creates the client and a fresh topic name.
     */
    @BeforeEach
    protected void createClient() {
        client = RawdataClient.create(configuration());
        topic = "tck-" + UUID.randomUUID();
    }

    /**
     * Closes the client.
     */
    @AfterEach
    protected void closeClient() {
        if (client != null) {
            client.close();
        }
    }

    private static RawdataMessage message(String position, int... sizes) {
        RawdataMessage.Builder builder = RawdataMessage.builder().position(position);
        for (int i = 0; i < sizes.length; i++) {
            byte[] payload = new byte[sizes[i]];
            for (int b = 0; b < payload.length; b++) {
                payload[b] = (byte) (position.hashCode() + i + b);
            }
            builder.put("payload" + (i + 1), payload);
        }
        return builder.build();
    }

    private void publish(String... positions) {
        try (RawdataProducer producer = client.producer(topic)) {
            for (String position : positions) {
                producer.publish(message(position, 5, 3));
            }
        }
    }

    private List<String> readAll(RawdataConsumer consumer) throws InterruptedException {
        List<String> positions = new ArrayList<>();
        @Nullable RawdataMessage message;
        while ((message = consumer.receive(1, TimeUnit.SECONDS)) != null) {
            positions.add(message.position());
        }
        return positions;
    }

    // ---- reading and writing

    /**
     * An unknown topic is empty.
     */
    @Test
    public void lastMessageOfEmptyTopicIsNull() {
        assertNull(client.lastMessage(topic));
    }

    /**
     * The last message follows what is published.
     */
    @Test
    public void lastMessageFollowsThePublishedMessages() {
        try (RawdataProducer producer = client.producer(topic)) {
            producer.publish(message("a", 5), message("b", 3));
            awaitPublished(client, topic);
            assertEquals("b", client.lastMessage(topic).position());
            producer.publish(message("c", 7));
            awaitPublished(client, topic);
            assertEquals("c", client.lastMessage(topic).position());
        }
    }

    /**
     * Every field of a message survives the store.
     *
     * @throws Exception on failure
     */
    @Test
    public void allFieldsSurvive() throws Exception {
        UUID id = RawdataIds.generate();
        RawdataMessage written = RawdataMessage.builder().id(id).orderingGroup("og1").sequenceNumber(7).position("a")
                .put("payload1", new byte[]{1, 2, 3}).put("payload2", new byte[]{4, 5}).build();
        try (RawdataProducer producer = client.producer(topic)) {
            producer.publish(written);
        }
        try (RawdataConsumer consumer = client.consumer(topic)) {
            @Nullable RawdataMessage read = consumer.receive(5, TimeUnit.SECONDS);
            assertNotNull(read);
            assertEquals(id, read.id());
            assertEquals("og1", read.orderingGroup());
            assertEquals(7, read.sequenceNumber());
            assertEquals("a", read.position());
            assertEquals(List.of("payload1", "payload2"), List.copyOf(read.keys()));
            assertArrayEquals(new byte[]{1, 2, 3}, read.get("payload1"));
            assertArrayEquals(new byte[]{4, 5}, read.get("payload2"));
            assertEquals(written, read);
        }
    }

    /**
     * Every character survives the store, a surrogate pair (an emoji) included, in the position, the ordering group,
     * a content key and a metadata key. An unpaired surrogate has no UTF-8 form, so a store would change it (two
     * different positions becoming one), and is refused as NUL is, by the builder and by every metadata method.
     *
     * @throws Exception on failure
     */
    @Test
    public void everyCharacterSurvivesAndUnpairedSurrogatesAreRefused() throws Exception {
        String text = "\u00fc-\u20ac-\uD83D\uDE00"; // ü, €, and 😀 as a surrogate pair
        RawdataMessage written = RawdataMessage.builder().position("p" + text).orderingGroup("g" + text)
                .put("k" + text, new byte[]{1}).build();
        try (RawdataProducer producer = client.producer(topic)) {
            producer.publish(written);
        }
        try (RawdataConsumer consumer = client.consumer(topic)) {
            @Nullable RawdataMessage read = consumer.receive(5, TimeUnit.SECONDS);
            assertNotNull(read);
            assertEquals(written.position(), read.position());
            assertEquals(written.orderingGroup(), read.orderingGroup());
            assertEquals(List.copyOf(written.keys()), List.copyOf(read.keys()));
        }
        RawdataMetadataClient metadata = client.metadata(topic);
        metadata.put("m" + text, new byte[]{2});
        assertArrayEquals(new byte[]{2}, metadata.get("m" + text));

        byte[] value = {1};
        for (String unpaired : List.of("a\uD800", "a\uD800b", "\uDC00", "a\uDC00\uD800b")) {
            RawdataMessage.Builder atPosition = RawdataMessage.builder().position(unpaired);
            assertThrows(IllegalArgumentException.class, atPosition::build, unpaired);
            RawdataMessage.Builder inGroup = RawdataMessage.builder().position("p").orderingGroup(unpaired);
            assertThrows(IllegalArgumentException.class, inGroup::build);
            RawdataMessage.Builder withContent = RawdataMessage.builder().position("p");
            assertThrows(IllegalArgumentException.class, () -> withContent.put(unpaired, value));
            assertThrows(IllegalArgumentException.class, () -> metadata.put(unpaired, value));
            assertThrows(IllegalArgumentException.class, () -> metadata.get(unpaired));
            assertThrows(IllegalArgumentException.class, () -> metadata.remove(unpaired));
        }
        assertEquals(Set.of("m" + text), metadata.keys(), "nothing else was written");
    }

    /**
     * A message without content and without an ordering group round-trips.
     *
     * @throws Exception on failure
     */
    @Test
    public void messageWithoutContentSurvives() throws Exception {
        try (RawdataProducer producer = client.producer(topic)) {
            producer.publish(RawdataMessage.builder().position("empty").build());
        }
        try (RawdataConsumer consumer = client.consumer(topic)) {
            @Nullable RawdataMessage read = consumer.receive(5, TimeUnit.SECONDS);
            assertNotNull(read);
            assertEquals("empty", read.position());
            assertNull(read.orderingGroup());
            assertEquals(Set.of(), read.keys());
        }
    }

    /**
     * An empty payload and a large payload round-trip.
     *
     * @throws Exception on failure
     */
    @Test
    public void emptyAndLargePayloadsSurvive() throws Exception {
        byte[] large = new byte[1024 * 1024 + 7];
        for (int i = 0; i < large.length; i++) {
            large[i] = (byte) (i * 31);
        }
        try (RawdataProducer producer = client.producer(topic)) {
            producer.publish(RawdataMessage.builder().position("p").put("empty", new byte[0]).put("large", large).build());
        }
        try (RawdataConsumer consumer = client.consumer(topic)) {
            RawdataMessage read = consumer.receive(5, TimeUnit.SECONDS);
            assertArrayEquals(new byte[0], read.get("empty"));
            assertArrayEquals(large, read.get("large"));
        }
    }

    /**
     * Changing an array after publishing it, or an array read back, changes nothing in the store.
     *
     * @throws Exception on failure
     */
    @Test
    public void contentIsCopiedInAndOut() throws Exception {
        byte[] payload = "hello".getBytes(StandardCharsets.UTF_8);
        try (RawdataProducer producer = client.producer(topic)) {
            producer.publish(RawdataMessage.builder().position("a").put("k", payload).build());
        }
        payload[0] = 'J';
        RawdataMessage last = client.lastMessage(topic);
        last.get("k")[0] = 'Y';
        assertEquals("hello", new String(client.lastMessage(topic).get("k"), StandardCharsets.UTF_8));
        try (RawdataConsumer consumer = client.consumer(topic)) {
            assertEquals("hello", new String(consumer.receive(5, TimeUnit.SECONDS).get("k"), StandardCharsets.UTF_8));
        }
    }

    /**
     * A message published after the consumer started waiting is received.
     *
     * @throws Exception on failure
     */
    @Test
    public void receiveWaitsForAMessage() throws Exception {
        try (RawdataConsumer consumer = client.consumer(topic)) {
            AtomicReference<Object> received = new AtomicReference<>();
            Thread receiver = new Thread(() -> {
                try {
                    received.set(consumer.receive(30, TimeUnit.SECONDS));
                } catch (Exception | Error e) { // NOSONAR: the receiving thread's outcome, checked below
                    received.set(e);
                }
            });
            receiver.start();
            awaitWaiting(receiver); // published only once the receive waits
            publish("late");
            receiver.join(TimeUnit.SECONDS.toMillis(30));
            assertFalse(receiver.isAlive(), "the receive returned");
            RawdataMessage message = assertInstanceOf(RawdataMessage.class, received.get());
            assertEquals("late", message.position());
        }
    }

    /**
     * A seek while an asynchronous receive waits at the end of the topic moves the receive too: it reads at the new
     * position, a message published before. This checks where it reads, not how soon: a provider may find it at its
     * next poll (the SPI's own tests check that a seek wakes the receive).
     *
     * @throws Exception on failure
     */
    @Test
    public void aSeekMovesAWaitingAsynchronousReceive() throws Exception {
        publish("a");
        try (RawdataConsumer consumer = client.consumer(topic)) {
            assertEquals("a", consumer.receive(30, TimeUnit.SECONDS).position());
            CompletableFuture<RawdataMessage> pending = consumer.receiveAsync(); // at the end: waits
            consumer.seek(0);
            assertEquals("a", pending.get(30, TimeUnit.SECONDS).position(), "read at the new position");
        }
    }

    /**
     * Receive returns null when nothing arrives before the timeout.
     *
     * @throws Exception on failure
     */
    @Test
    public void receiveReturnsNullOnTimeout() throws Exception {
        try (RawdataConsumer consumer = client.consumer(topic)) {
            assertNull(consumer.receive(100, TimeUnit.MILLISECONDS));
            assertNull(consumer.receive(Duration.ofMillis(100)));
            assertNull(consumer.receive(Duration.ZERO), "zero returns at once");
        }
    }

    /**
     * {@code receive(Duration)} takes a timeout as long as a {@link Duration} can be, without overflowing, and refuses a
     * negative one.
     *
     * @throws Exception on failure
     */
    @Test
    public void receiveTakesADuration() throws Exception {
        publish("a", "b");
        awaitPublished(client, topic);
        try (RawdataConsumer consumer = client.consumer(topic)) {
            @Nullable RawdataMessage first = consumer.receive(Duration.ofSeconds(Long.MAX_VALUE, 999_999_999));
            assertNotNull(first);
            assertEquals("a", first.position());
            @Nullable RawdataMessage second = consumer.receive(Duration.ofSeconds(5));
            assertNotNull(second);
            assertEquals("b", second.position());
            Duration negative = Duration.ofMillis(-1);
            assertThrows(IllegalArgumentException.class, () -> consumer.receive(negative));
        }
    }

    /**
     * Messages of one producer are read in the order they were published.
     *
     * @throws Exception on failure
     */
    @Test
    public void messagesAreReadInOrder() throws Exception {
        try (RawdataProducer producer = client.producer(topic)) {
            producer.publish(message("a", 5), message("b", 3), message("c", 7));
            producer.publish(List.of(message("d", 1), message("e", 2)));
        }
        try (RawdataConsumer consumer = client.consumer(topic)) {
            assertEquals(List.of("a", "b", "c", "d", "e"), readAll(consumer));
        }
    }

    /**
     * Producers that follow each other on a topic keep the order, also within one millisecond.
     *
     * @throws Exception on failure
     */
    @Test
    public void producersThatFollowEachOtherKeepTheOrder() throws Exception {
        for (int round = 0; round < 20; round++) {
            publish("r" + round + "a", "r" + round + "b");
        }
        List<String> expected = new ArrayList<>();
        for (int round = 0; round < 20; round++) {
            expected.add("r" + round + "a");
            expected.add("r" + round + "b");
        }
        try (RawdataConsumer consumer = client.consumer(topic)) {
            assertEquals(expected, readAll(consumer));
        }
    }

    /**
     * A generated id is greater than an id the caller gave the message before it.
     *
     * @throws Exception on failure
     */
    @Test
    public void generatedIdFollowsAGivenId() throws Exception {
        List<String> expected = new ArrayList<>();
        for (int round = 0; round < 20; round++) {
            @Nullable RawdataMessage last = client.lastMessage(topic);
            // a given id just after the topic's last, often in the same millisecond as the generated one that follows
            UUID given = RawdataIds.next(last == null ? RawdataIds.beginningOfTime() : last.id());
            try (RawdataProducer producer = client.producer(topic)) {
                producer.publish(
                        RawdataMessage.builder().id(given).position("r" + round + "given").build(),
                        RawdataMessage.builder().position("r" + round + "generated").build());
            }
            expected.add("r" + round + "given");
            expected.add("r" + round + "generated");
        }
        try (RawdataConsumer consumer = client.consumer(topic)) {
            assertEquals(expected, readAll(consumer));
        }
    }

    /**
     * A given id is kept as it is, in any order, as in 2.x: it may be lower than ids already in the topic, and lower
     * than the one before it in the same call. A reader of the whole topic gets every message once; where a late id is
     * read is up to the provider (in id order, or after what was published before it).
     *
     * @throws InterruptedException if interrupted while waiting
     */
    @Test
    public void givenIdsInAnyOrderAreKept() throws InterruptedException {
        publish("a");
        RawdataMessage last = client.lastMessage(topic);
        UUID lower = RawdataIds.beginningOf(last.timestamp() - 1);
        UUID ahead = RawdataIds.next(last.id());
        try (RawdataProducer producer = client.producer(topic)) {
            producer.publish(RawdataMessage.builder().id(lower).position("lower").build());
            producer.publish(RawdataMessage.builder().id(RawdataIds.next(ahead)).position("first").build(),
                    RawdataMessage.builder().id(ahead).position("second").build());
        }
        try (RawdataConsumer consumer = client.consumer(topic)) {
            List<String> read = readAll(consumer);
            read.sort(null);
            assertEquals(List.of("a", "first", "lower", "second"), read);
        }
    }

    /**
     * An id is unique within a topic: publishing the same message again is a no-op, whether the first is still being
     * written, already published, or published by a client before a restart, and also within one call; a consumer
     * reads it once. A given id below the topic's greatest is checked as well.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    @Test
    public void publishingAMessageAgainWritesItOnce() throws InterruptedException {
        publish("a");
        RawdataMessage last = client.lastMessage(topic);
        RawdataMessage ahead = RawdataMessage.builder().id(RawdataIds.next(last.id())).position("ahead")
                .orderingGroup("group").sequenceNumber(7).put("k1", new byte[]{1, 2}).put("k2", new byte[]{3}).build();
        RawdataMessage lower = RawdataMessage.builder().id(RawdataIds.beginningOf(last.timestamp() - 1)).position("lower")
                .put("k", new byte[]{4}).build();
        try (RawdataProducer producer = client.producer(topic)) {
            producer.publish(ahead, lower);
            producer.publish(ahead); // still being written
            producer.publish(lower, lower, message("b"));
        }
        awaitPublished(client, topic);
        try (RawdataProducer producer = client.producer(topic)) {
            producer.publish(ahead, lower); // published
        }
        awaitPublished(client, topic);
        if (clientsShareTheStore()) {
            client.close();
            client = RawdataClient.create(configuration());
            try (RawdataProducer producer = client.producer(topic)) {
                producer.publish(lower, ahead); // by a client before a restart
            }
            awaitPublished(client, topic);
        }
        try (RawdataConsumer consumer = client.consumer(topic)) {
            List<String> read = readAll(consumer);
            read.sort(null);
            assertEquals(List.of("a", "ahead", "b", "lower"), read);
        }
    }

    /**
     * A different message under an id that is taken, in the topic or earlier in the same call, is refused with
     * RawdataDuplicateIdException, and nothing of the call is written. A message with its content keys in another
     * order is a different message.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    @Test
    public void aDifferentMessageUnderATakenIdIsRefused() throws InterruptedException {
        publish("a");
        UUID id = RawdataIds.next(client.lastMessage(topic).id());
        RawdataMessage first = RawdataMessage.builder().id(id).position("first").put("k1", new byte[]{1}).put("k2", new byte[]{2}).build();
        List<RawdataMessage> others = List.of(
                RawdataMessage.builder().id(id).position("other").put("k1", new byte[]{1}).put("k2", new byte[]{2}).build(),
                RawdataMessage.builder().id(id).position("first").put("k1", new byte[]{1}).put("k2", new byte[]{9}).build(),
                RawdataMessage.builder().id(id).position("first").put("k2", new byte[]{2}).put("k1", new byte[]{1}).build(),
                RawdataMessage.builder().id(id).position("first").sequenceNumber(1).put("k1", new byte[]{1}).put("k2", new byte[]{2}).build());
        RawdataMessage b = message("b");
        RawdataMessage other0 = others.get(0);
        try (RawdataProducer producer = client.producer(topic)) {
            RawdataDuplicateIdException inOneCall = assertThrows(RawdataDuplicateIdException.class,
                    () -> producer.publish(b, first, other0));
            assertEquals(id, inOneCall.id());
            assertEquals(topic, inOneCall.topic());
            producer.publish(first);
            RawdataMessage c = message("c");
            for (RawdataMessage other : others) {
                assertThrows(RawdataDuplicateIdException.class, () -> producer.publish(c, other)); // being written
            }
        }
        awaitPublished(client, topic);
        RawdataMessage d = message("d");
        try (RawdataProducer producer = client.producer(topic)) {
            for (RawdataMessage other : others) {
                assertThrows(RawdataDuplicateIdException.class, () -> producer.publish(d, other)); // published
            }
            producer.publish(message("e"));
        }
        try (RawdataConsumer consumer = client.consumer(topic)) {
            assertEquals(List.of("a", "first", "e"), readAll(consumer));
        }
    }

    /**
     * A message read back, with the id the producer gave it, and published again is a no-op: how an application
     * repeats a message it gave no id.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    @Test
    public void aMessageReadBackAndPublishedAgainIsWrittenOnce() throws InterruptedException {
        publish("a", "b");
        List<RawdataMessage> read = new ArrayList<>();
        try (RawdataConsumer consumer = client.consumer(topic)) {
            read.addAll(consumer.receiveUpTo(10, Duration.ofSeconds(1)));
        }
        assertEquals(2, read.size());
        try (RawdataProducer producer = client.producer(topic)) {
            producer.publish(read);
            producer.publish(read.get(1), read.get(0));
        }
        awaitPublished(client, topic);
        try (RawdataConsumer consumer = client.consumer(topic)) {
            assertEquals(List.of("a", "b"), readAll(consumer));
        }
    }

    /**
     * A different message under an id the producer gave is refused, as under a given id.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    @Test
    public void aDifferentMessageUnderAGeneratedIdIsRefused() throws InterruptedException {
        publish("a");
        UUID generated = client.lastMessage(topic).id();
        RawdataMessage other = RawdataMessage.builder().id(generated).position("other").build();
        try (RawdataProducer producer = client.producer(topic)) {
            RawdataDuplicateIdException refused = assertThrows(RawdataDuplicateIdException.class,
                    () -> producer.publish(other));
            assertEquals(generated, refused.id());
        }
        awaitPublished(client, topic);
        try (RawdataConsumer consumer = client.consumer(topic)) {
            assertEquals(List.of("a"), readAll(consumer));
        }
    }

    /**
     * Producers of one client that publish one new id at once write it once: with the same message, every publish
     * succeeds; with different messages, one succeeds and the others are refused. The check and the write are one
     * step.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    public void producersPublishingOneIdAtOnceWriteItOnce() throws Exception {
        int threads = 8;
        UUID same = RawdataIds.generate();
        UUID contested = RawdataIds.next(same);
        RawdataMessage repeated = RawdataMessage.builder().id(same).position("same").put("k", new byte[]{1}).build();
        List<Future<Boolean>> results = new ArrayList<>();
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            for (int t = 0; t < threads; t++) {
                RawdataMessage different = RawdataMessage.builder().id(contested).position("p" + t).build();
                results.add(executor.submit(() -> {
                    start.await();
                    try (RawdataProducer producer = client.producer(topic)) {
                        producer.publish(repeated);
                        try {
                            producer.publish(different);
                            return true;
                        } catch (RawdataDuplicateIdException e) {
                            assertEquals(contested, e.id());
                            return false;
                        }
                    }
                }));
            }
            start.countDown();
            int written = 0;
            for (Future<Boolean> result : results) {
                written += result.get(60, TimeUnit.SECONDS) ? 1 : 0;
            }
            assertEquals(1, written, "one of the different messages is written");
        } finally {
            executor.shutdownNow();
        }
        awaitPublished(client, topic);
        try (RawdataConsumer consumer = client.consumer(topic)) {
            List<String> read = readAll(consumer);
            assertEquals(2, read.size(), "each id once: " + read);
            assertTrue(read.contains("same"));
            assertTrue(read.stream().anyMatch(position -> position.matches("p[0-7]")), "one of the different messages: " + read);
        }
    }

    /**
     * A publishAsync with a taken id fails its future with RawdataDuplicateIdException, writing nothing.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    public void anAsynchronousPublishOfATakenIdFails() throws Exception {
        publish("a");
        UUID id = client.lastMessage(topic).id();
        try (RawdataProducer producer = client.producer(topic)) {
            CompletableFuture<Void> future = producer.publishAsync(message("b"),
                    RawdataMessage.builder().id(id).position("other").build());
            ExecutionException failed = assertThrows(ExecutionException.class, () -> future.get(30, TimeUnit.SECONDS));
            RawdataDuplicateIdException refused = assertInstanceOf(RawdataDuplicateIdException.class, failed.getCause());
            assertEquals(id, refused.id());
            assertEquals(topic, refused.topic());
        }
        awaitPublished(client, topic);
        try (RawdataConsumer consumer = client.consumer(topic)) {
            assertEquals(List.of("a"), readAll(consumer));
        }
    }

    /**
     * A copy run again into the same target writes nothing: the target holds each message once, as after the first.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    public void aCopyRunAgainWritesNothingTwice() throws Exception {
        for (int i = 0; i < 20; i++) {
            publish("m" + i);
        }
        String target = topic + "-copy";
        for (int run = 0; run < 2; run++) {
            try (RawdataConsumer from = client.consumer(topic); RawdataProducer to = client.producer(target)) {
                assertEquals(20, RawdataCopy.copy(from, to, 6, Duration.ZERO));
            }
        }
        awaitPublished(client, target);
        try (RawdataConsumer source = client.consumer(topic); RawdataConsumer copy = client.consumer(target)) {
            assertEquals(readAll(source), readAll(copy));
        }
    }

    /**
     * An id the producer gives follows the greatest id in the topic, also after a given id lower than it.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    @Test
    public void generatedIdsFollowTheGreatestId() throws InterruptedException {
        publish("a");
        RawdataMessage last = client.lastMessage(topic);
        UUID high = RawdataIds.next(RawdataIds.next(last.id()));
        try (RawdataProducer producer = client.producer(topic)) {
            producer.publish(RawdataMessage.builder().id(high).position("high").build());
            producer.publish(RawdataMessage.builder().id(RawdataIds.beginningOf(last.timestamp() - 1)).position("late").build());
            producer.publish(RawdataMessage.builder().position("fresh").build());
        }
        try (RawdataConsumer consumer = client.consumer(topic)) {
            @Nullable RawdataMessage message;
            @Nullable UUID fresh = null;
            while ((message = consumer.receive(1, TimeUnit.SECONDS)) != null) {
                if (message.position().equals("fresh")) {
                    fresh = message.id();
                }
            }
            assertNotNull(fresh);
            assertTrue(RawdataIds.ORDER.compare(fresh, high) > 0, "a generated id follows the greatest given one");
        }
    }

    /**
     * Producers in parallel threads lose nothing, and every message has a unique id.
     *
     * @throws Exception on failure
     */
    @Test
    public void parallelProducersLoseNothing() throws Exception {
        int threads = 4;
        int perThread = 50;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>();
            CountDownLatch start = new CountDownLatch(1);
            for (int t = 0; t < threads; t++) {
                int thread = t;
                futures.add(executor.submit(() -> {
                    start.await();
                    try (RawdataProducer producer = client.producer(topic)) {
                        for (int i = 0; i < perThread; i++) {
                            producer.publish(message("t" + thread + "-" + i, 3));
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }
        List<RawdataMessage> read = new ArrayList<>();
        try (RawdataConsumer consumer = client.consumer(topic)) {
            @Nullable RawdataMessage message;
            while ((message = consumer.receive(1, TimeUnit.SECONDS)) != null) {
                read.add(message);
            }
        }
        assertEquals(threads * perThread, read.size());
        for (int i = 1; i < read.size(); i++) {
            assertTrue(RawdataIds.ORDER.compare(read.get(i - 1).id(), read.get(i).id()) < 0, "ids must strictly increase");
        }
        for (int t = 0; t < threads; t++) {
            String prefix = "t" + t + "-";
            List<String> ofThread = read.stream().map(RawdataMessage::position).filter(p -> p.startsWith(prefix)).toList();
            List<String> expected = new ArrayList<>();
            for (int i = 0; i < perThread; i++) {
                expected.add(prefix + i);
            }
            assertEquals(expected, ofThread, "each producer's own order is kept");
        }
    }

    /**
     * Asynchronous publish and receive.
     *
     * @throws Exception on failure
     */
    @Test
    public void asynchronousPublishAndReceive() throws Exception {
        try (RawdataProducer producer = client.producer(topic); RawdataConsumer consumer = client.consumer(topic)) {
            CompletableFuture<RawdataMessage> received = consumer.receiveAsync();
            producer.publishAsync(message("a", 5)).get(30, TimeUnit.SECONDS);
            assertEquals("a", received.get(30, TimeUnit.SECONDS).position());
            producer.publishAsync(List.of(message("b", 1), message("c", 1))).get(30, TimeUnit.SECONDS);
            assertEquals("b", consumer.receiveAsync().get(30, TimeUnit.SECONDS).position());
            assertEquals("c", consumer.receiveAsync().get(30, TimeUnit.SECONDS).position());
        }
    }

    /**
     * An asynchronous receive that is cancelled, times out, or is completed by the caller before a message comes takes
     * no message: the consumer's next receives get every message, in order.
     *
     * @throws Exception on failure
     */
    @Test
    public void aCancelledTimedOutOrCompletedAsynchronousReceiveLosesNoMessage() throws Exception {
        try (RawdataConsumer consumer = client.consumer(topic)) {
            consumer.receiveAsync().cancel(false);
            RawdataMessage callers = RawdataMessage.builder().position("the caller's").build();
            CompletableFuture<RawdataMessage> completed = consumer.receiveAsync();
            assertTrue(completed.complete(callers), "the caller completes its own future");
            assertSame(callers, completed.get(), "the caller's dependents see the caller's message");
            CompletableFuture<RawdataMessage> timedOut = consumer.receiveAsync().orTimeout(50, TimeUnit.MILLISECONDS);
            ExecutionException expired = assertThrows(ExecutionException.class, () -> timedOut.get(30, TimeUnit.SECONDS));
            assertInstanceOf(TimeoutException.class, expired.getCause());
            publish("a", "b");
            awaitPublished(client, topic);
            assertEquals(List.of("a", "b"), readAll(consumer));
        }
    }

    /**
     * Two consumers read the same messages independently.
     *
     * @throws Exception on failure
     */
    @Test
    public void consumersReadIndependently() throws Exception {
        publish("a", "b", "c");
        try (RawdataConsumer first = client.consumer(topic); RawdataConsumer second = client.consumer(topic)) {
            assertEquals("a", first.receive(5, TimeUnit.SECONDS).position());
            assertEquals(List.of("a", "b", "c"), readAll(second));
            assertEquals(List.of("b", "c"), readAll(first));
        }
    }

    // ---- starting points

    /**
     * A consumer can start after or at a position.
     *
     * @throws Exception on failure
     */
    @Test
    public void consumerStartsAtAPosition() throws Exception {
        publish("a", "b", "c", "d");
        long now = System.currentTimeMillis();
        try (RawdataConsumer consumer = client.consumer(topic, "a", now, Duration.ofMinutes(1))) {
            assertEquals("b", consumer.receive(5, TimeUnit.SECONDS).position());
        }
        try (RawdataConsumer consumer = client.consumer(topic, "b", now, Duration.ofMinutes(1))) {
            assertEquals("c", consumer.receive(5, TimeUnit.SECONDS).position());
        }
        try (RawdataConsumer consumer = client.consumer(topic, "c", true, now, Duration.ofMinutes(1))) {
            assertEquals("c", consumer.receive(5, TimeUnit.SECONDS).position());
        }
        try (RawdataConsumer consumer = client.consumer(topic, "d", now, Duration.ofMinutes(1))) {
            assertNull(consumer.receive(200, TimeUnit.MILLISECONDS));
        }
    }

    /**
     * Positions need not be unique: a start at a position finds the first message with it.
     *
     * @throws Exception on failure
     */
    @Test
    public void aStartAtARepeatedPositionFindsTheFirstMessageWithIt() throws Exception {
        publish("a", "x", "b", "x", "c");
        long now = System.currentTimeMillis();
        try (RawdataConsumer consumer = client.consumer(topic, "x", true, now, Duration.ofMinutes(1))) {
            assertEquals(List.of("x", "b", "x", "c"), readAll(consumer));
        }
        try (RawdataConsumer consumer = client.consumer(topic, "x", now, Duration.ofMinutes(1))) {
            assertEquals(List.of("b", "x", "c"), readAll(consumer));
        }
    }

    /**
     * A cursor at an id needs a UUIDv7, and a consumer refuses a cursor that is not its provider's.
     */
    @Test
    public void aCursorNeedsAUuidV7AndTheProvidersOwnType() {
        UUID random = UUID.randomUUID(); // version 4
        assertThrows(IllegalArgumentException.class, () -> client.cursorOf(topic, random, true));
        RawdataCursor foreign = new RawdataCursor() {
        };
        assertThrows(IllegalArgumentException.class, () -> client.consumer(topic, foreign));
    }

    /**
     * A consumer can start after or at an id.
     *
     * @throws Exception on failure
     */
    @Test
    public void consumerStartsAtAnId() throws Exception {
        publish("a", "b", "c");
        UUID idOfB;
        try (RawdataConsumer consumer = client.consumer(topic)) {
            consumer.receive(5, TimeUnit.SECONDS);
            idOfB = consumer.receive(5, TimeUnit.SECONDS).id();
        }
        try (RawdataConsumer consumer = client.consumer(topic, idOfB)) {
            assertEquals(List.of("c"), readAll(consumer));
        }
        try (RawdataConsumer consumer = client.consumer(topic, idOfB, true)) {
            assertEquals(List.of("b", "c"), readAll(consumer));
        }
    }

    /**
     * The search range of a position includes both ends, so a tolerance of 0 finds a message written in exactly that
     * millisecond.
     */
    @Test
    public void positionIsFoundWithZeroTolerance() {
        publish("a");
        long timestamp = client.lastMessage(topic).timestamp();
        assertNotNull(client.cursorOf(topic, "a", true, timestamp, Duration.ZERO));
    }

    /**
     * A tolerance as long as a {@link Duration} can be is searched without overflowing: from now or the latest time it
     * finds the position, from the earliest it reaches only to 1970. A negative tolerance is refused.
     */
    @Test
    public void anyToleranceIsSearchedAndANegativeOneIsRefused() {
        publish("a");
        Duration longest = Duration.ofSeconds(Long.MAX_VALUE, 999_999_999);
        assertNotNull(client.cursorOf(topic, "a", true, System.currentTimeMillis(), longest));
        assertNotNull(client.cursorOf(topic, "a", true, Long.MAX_VALUE, longest));
        assertThrows(RawdataNoSuchPositionException.class, // from the earliest time, it reaches only to 1970
                () -> client.cursorOf(topic, "a", true, Long.MIN_VALUE, longest));
        long now = System.currentTimeMillis();
        Duration negative = Duration.ofMillis(-1);
        assertThrows(IllegalArgumentException.class, () -> client.cursorOf(topic, "a", true, now, negative));
    }

    /**
     * {@code receiveUpTo} takes a timeout as long as a {@link Duration} can be, without overflowing.
     *
     * @throws Exception on failure
     */
    @Test
    public void receiveUpToTakesTheLongestTimeout() throws Exception {
        publish("a");
        awaitPublished(client, topic);
        try (RawdataConsumer consumer = client.consumer(topic)) {
            List<? extends RawdataMessage> received = consumer.receiveUpTo(10, Duration.ofSeconds(Long.MAX_VALUE, 999_999_999));
            assertEquals("a", received.get(0).position());
        }
    }

    /**
     * An unknown position, or any position in an empty topic, is not found.
     */
    @Test
    public void unknownPositionIsNotFound() {
        Duration window = Duration.ofMinutes(1);
        long empty = System.currentTimeMillis();
        assertThrows(RawdataNoSuchPositionException.class, () -> client.cursorOf(topic, "x", true, empty, window));
        publish("a", "b");
        long published = System.currentTimeMillis();
        assertThrows(RawdataNoSuchPositionException.class, () -> client.cursorOf(topic, "x", true, published, window));
    }

    /**
     * Seek moves to the first message written at or after a time.
     *
     * @throws Exception on failure
     */
    @Test
    public void seekMovesToATime() throws Exception {
        long[] before = new long[4];
        String[] positions = {"a", "b", "c", "d"};
        try (RawdataProducer producer = client.producer(topic)) {
            for (int i = 0; i < positions.length; i++) {
                before[i] = nextMillisecond(); // after every message published so far
                producer.publish(message(positions[i], 3));
            }
        }
        long after = nextMillisecond();
        try (RawdataConsumer consumer = client.consumer(topic)) {
            consumer.seek(after);
            assertNull(consumer.receive(200, TimeUnit.MILLISECONDS));
            consumer.seek(before[3]);
            assertEquals("d", consumer.receive(5, TimeUnit.SECONDS).position());
            consumer.seek(before[1]);
            assertEquals("b", consumer.receive(5, TimeUnit.SECONDS).position());
            consumer.seek(before[2]);
            assertEquals("c", consumer.receive(5, TimeUnit.SECONDS).position());
            consumer.seek(before[0]);
            assertEquals("a", consumer.receive(5, TimeUnit.SECONDS).position());
        }
    }

    // ---- metadata

    /**
     * Metadata entries can be written, listed, read, replaced and removed, and every metadata client of the topic sees
     * them.
     */
    @Test
    public void metadataIsKeptPerTopic() {
        RawdataMetadataClient metadata = client.metadata(topic);
        assertEquals(topic, metadata.topic());
        assertEquals(Set.of(), metadata.keys());
        assertNull(metadata.get("missing"));
        metadata.put("key-1", "Value-1".getBytes(StandardCharsets.UTF_8));
        metadata.put("key-2", "Value-2".getBytes(StandardCharsets.UTF_8));
        RawdataMetadataClient again = client.metadata(topic);
        assertEquals(Set.of("key-1", "key-2"), again.keys());
        assertEquals("Value-1", new String(again.get("key-1"), StandardCharsets.UTF_8));
        again.put("key-2", "Overwritten".getBytes(StandardCharsets.UTF_8));
        assertEquals("Overwritten", new String(metadata.get("key-2"), StandardCharsets.UTF_8));
        metadata.remove("key-1").remove("key-1");
        assertEquals(Set.of("key-2"), metadata.keys());
        assertEquals(Set.of(), client.metadata(topic + "-other").keys());
    }

    /**
     * The metadata of a topic never written is empty: keys are none, get finds nothing, remove does nothing, and the
     * topic still has no messages. (Whether reading creates anything in the store is for each provider's own tests.)
     */
    @Test
    public void metadataOfATopicNeverWrittenIsEmpty() {
        RawdataMetadataClient metadata = client.metadata(topic);
        metadata.remove("missing");
        assertEquals(Set.of(), metadata.keys());
        assertNull(metadata.get("missing"));
        assertNull(client.lastMessage(topic));
    }

    /**
     * The keys are an unmodifiable snapshot, sorted in String's natural order (not a database's collation): a later
     * put does not change it.
     */
    @Test
    public void metadataKeysAreASortedSnapshot() {
        RawdataMetadataClient metadata = client.metadata(topic);
        for (String key : List.of("b", "c", "_", "a", "B")) {
            metadata.put(key, new byte[]{1});
        }
        Set<String> keys = metadata.keys();
        assertEquals(List.of("B", "_", "a", "b", "c"), new ArrayList<>(keys), "sorted");
        assertThrows(UnsupportedOperationException.class, () -> keys.add("d"));
        metadata.put("d", new byte[]{1});
        assertEquals(5, keys.size(), "a snapshot");
        assertEquals(List.of("B", "_", "a", "b", "c", "d"), new ArrayList<>(metadata.keys()));
    }

    /**
     * Metadata values are copied in and out.
     */
    @Test
    public void metadataIsCopiedInAndOut() {
        byte[] value = {1, 2, 3};
        RawdataMetadataClient metadata = client.metadata(topic);
        metadata.put("k", value);
        value[0] = 9;
        metadata.get("k")[1] = 9;
        assertArrayEquals(new byte[]{1, 2, 3}, metadata.get("k"));
    }

    /**
     * A metadata key is any string without NUL, up to the portable length: case, the empty string, dots and slashes
     * mean nothing special. A key with NUL is refused by every method that takes a key.
     */
    @Test
    public void metadataKeysAreAnyStringWithoutNul() {
        List<String> keys = List.of("Key", "key", "", "..", "../escape", "a/b", "ü € 😀", ".hidden",
                "x".repeat(RawdataMetadataClient.MAX_KEY_BYTES));
        RawdataMetadataClient metadata = client.metadata(topic);
        for (int i = 0; i < keys.size(); i++) {
            metadata.put(keys.get(i), new byte[]{(byte) i});
        }
        assertEquals(Set.copyOf(keys), metadata.keys());
        for (int i = 0; i < keys.size(); i++) {
            assertArrayEquals(new byte[]{(byte) i}, metadata.get(keys.get(i)), keys.get(i));
        }
        metadata.remove("..");
        assertNull(metadata.get(".."));
        assertNotNull(metadata.get("../escape"));
        byte[] value = {1};
        assertThrows(IllegalArgumentException.class, () -> metadata.put("a\0b", value));
        assertThrows(IllegalArgumentException.class, () -> metadata.get("a\0b"));
        assertThrows(IllegalArgumentException.class, () -> metadata.remove("a\0b"));
        assertEquals(keys.size() - 1, metadata.keys().size());
    }

    /**
     * A key at the limit, {@link RawdataMetadataClient#MAX_KEY_BYTES} bytes in UTF-8, works, also when it does not
     * compress; one byte longer is refused with IllegalArgumentException by put, get and remove, and nothing is
     * written. The same in every provider.
     */
    @Test
    public void aMetadataKeyOverTheLimitIsRefused() {
        RawdataMetadataClient metadata = client.metadata(topic);
        String atLimit = incompressible(RawdataMetadataClient.MAX_KEY_BYTES);
        String overLimit = atLimit + "k";
        byte[] value = {1};
        metadata.put(atLimit, value);
        assertArrayEquals(value, metadata.get(atLimit));
        assertThrows(IllegalArgumentException.class, () -> metadata.put(overLimit, value));
        assertThrows(IllegalArgumentException.class, () -> metadata.get(overLimit));
        assertThrows(IllegalArgumentException.class, () -> metadata.remove(overLimit));
        assertEquals(Set.of(atLimit), metadata.keys());
    }

    /**
     * The configured limits ({@link RawdataLimits}) hold the same in every provider: a position and a publish call
     * exactly at their limits are published, one byte more is refused with IllegalArgumentException, synchronously or
     * through the future, and nothing of a refused call is written.
     *
     * @throws Exception on failure
     */
    @Test
    public void theConfiguredLimitsAreTheSameInEveryProvider() throws Exception {
        Map<String, String> limited = withLimits(configuration(), 100, 1000);
        String position = incompressible(100);
        RawdataMessage atPositionLimit = RawdataMessage.builder().position(position).build();
        RawdataMessage overPositionLimit = RawdataMessage.builder().position(position + "x").build();
        // position "p" and key "k" are 1 byte each: with the framing, this content makes a call of exactly 1000
        int content = 1000 - 2 - RawdataLimits.MESSAGE_OVERHEAD_BYTES - RawdataLimits.CONTENT_OVERHEAD_BYTES;
        RawdataMessage atPublishLimit = RawdataMessage.builder().position("p").put("k", new byte[content]).build();
        assertEquals(1000, RawdataLimits.size(atPublishLimit));
        RawdataMessage oneByte = RawdataMessage.builder().position("q").build();
        try (RawdataClient limitedClient = RawdataClient.create(limited)) {
            try (RawdataProducer producer = limitedClient.producer(topic)) {
                producer.publish(atPositionLimit);
                producer.publish(atPublishLimit);
                assertThrows(IllegalArgumentException.class, () -> producer.publish(oneByte, overPositionLimit));
                assertThrows(IllegalArgumentException.class, () -> producer.publish(atPublishLimit, oneByte));
                ExecutionException async = assertThrows(ExecutionException.class,
                        () -> producer.publishAsync(atPublishLimit, oneByte).get(30, TimeUnit.SECONDS));
                assertInstanceOf(IllegalArgumentException.class, async.getCause());
            }
            awaitPublished(limitedClient, topic);
            try (RawdataConsumer consumer = limitedClient.consumer(topic)) {
                List<? extends RawdataMessage> read = consumer.receiveUpTo(10, Duration.ofSeconds(5));
                assertEquals(List.of(position, "p"), read.stream().map(RawdataMessage::position).toList(),
                        "nothing of a refused call is written");
            }
        }
    }

    /**
     * Limits out of range, or not whole numbers, are refused when the client is created, in every provider.
     */
    @Test
    public void invalidLimitsAreRefusedWhenTheClientIsCreated() {
        int ceiling = RawdataLimits.MAX_PUBLISH_BYTES_CEILING;
        assertRefusedAtCreation(withLimits(configuration(), 100, ceiling + 1));
        assertRefusedAtCreation(withLimits(configuration(), 0, 1000));
        assertRefusedAtCreation(withLimits(configuration(), 1000 - RawdataLimits.MESSAGE_OVERHEAD_BYTES + 1, 1000));
        Map<String, String> notANumber = new HashMap<>(configuration());
        notANumber.put(RawdataLimits.MAX_POSITION_BYTES, "2 KiB");
        assertRefusedAtCreation(notANumber);
        try (RawdataClient atTheCeiling = RawdataClient.create(withLimits(configuration(),
                ceiling - RawdataLimits.MESSAGE_OVERHEAD_BYTES, ceiling))) {
            assertNull(atTheCeiling.lastMessage(topic));
        }
    }

    /**
     * A long position and a long content key that do not compress, as ids or cursors from a source system may be, are
     * stored, read back and found by a seek in every provider: no store limits them below the configured limits.
     *
     * @throws Exception on failure
     */
    @Test
    public void aLongPositionAndContentKeyAreStoredAndFound() throws Exception {
        int length = 64 * 1024;
        Map<String, String> limited = withLimits(configuration(), length, RawdataLimits.DEFAULT_MAX_PUBLISH_BYTES);
        String position = incompressible(length);
        String key = incompressible(length - 1) + "k";
        long before = System.currentTimeMillis();
        try (RawdataClient limitedClient = RawdataClient.create(limited)) {
            try (RawdataProducer producer = limitedClient.producer(topic)) {
                producer.publish(message("first"));
                producer.publish(RawdataMessage.builder().position(position).put(key, new byte[]{1}).build());
                producer.publish(message("last"));
            }
            awaitPublished(limitedClient, topic);
            try (RawdataConsumer consumer = limitedClient.consumer(topic)) {
                List<? extends RawdataMessage> read = consumer.receiveUpTo(10, Duration.ofSeconds(5));
                assertEquals(3, read.size());
                assertEquals(position, read.get(1).position());
                assertEquals(Set.of(key), read.get(1).keys());
                assertArrayEquals(new byte[]{1}, read.get(1).get(key));
            }
            try (RawdataConsumer consumer = limitedClient.consumer(topic,
                    limitedClient.cursorOf(topic, position, true, before, Duration.ofMinutes(5)))) {
                assertEquals(position, consumer.receive(5, TimeUnit.SECONDS).position());
                assertEquals("last", consumer.receive(5, TimeUnit.SECONDS).position());
            }
        }
    }

    private static void assertRefusedAtCreation(Map<String, String> configuration) {
        assertThrows(IllegalArgumentException.class, () -> createAndClose(configuration));
    }

    private static void createAndClose(Map<String, String> configuration) {
        RawdataClient.create(configuration).close();
    }

    private static Map<String, String> withLimits(Map<String, String> configuration, int maxPositionBytes, int maxPublishBytes) {
        Map<String, String> limited = new HashMap<>(configuration);
        limited.put(RawdataLimits.MAX_POSITION_BYTES, Integer.toString(maxPositionBytes));
        limited.put(RawdataLimits.MAX_PUBLISH_BYTES, Integer.toString(maxPublishBytes));
        return limited;
    }

    /**
     * Characters without repeats a store could compress away, as an id or a cursor from a source system has.
     */
    private static String incompressible(int length) {
        String alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        SplittableRandom random = new SplittableRandom(length);
        StringBuilder builder = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            builder.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return builder.toString();
    }

    // ---- a crash of the writing process

    /**
     * A publish that returned survives a crash of the process, and once the restarted process has a producer of the
     * topic, {@code lastMessage} holds it: a writer resumes exactly after its last returned publish. The restarted
     * writer goes on, and readers get every returned message once, in order.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    @Test
    public void aReturnedPublishSurvivesACrashAndLastMessageHoldsItOnceAProducerExists() throws InterruptedException {
        assumeTrue(clientsShareTheStore(), "the provider keeps a store per client");
        Map<String, String> crashedConfiguration = crashingConfiguration();
        RawdataClient crashed = RawdataClient.create(crashedConfiguration);
        try {
            RawdataProducer producer = crashed.producer(topic);
            List<String> published = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                producer.publish(message("m" + i, 5, 3)); // one call each; the producer and client are never closed
                published.add("m" + i);
            }
            try (RawdataClient restarted = RawdataClient.create(afterCrash(crashedConfiguration))) {
                RawdataProducer next = restarted.producer(topic);
                @Nullable RawdataMessage last = restarted.lastMessage(topic);
                assertNotNull(last, "the returned publishes survived");
                assertEquals("m4", last.position(), "exact once a producer exists");
                next.publish(message("after", 5));
                awaitPublished(restarted, topic);
                published.add("after");
                try (RawdataConsumer consumer = client.consumer(topic)) {
                    assertEquals(published, readAll(consumer), "every returned publish once, then the next");
                }
            }
        } finally {
            try {
                crashed.close();
            } catch (RawdataException e) {
                // A crashed process never closes; closing it now may find its segment taken by the restarted one.
            }
        }
    }

    // ---- one writer, several clients

    /**
     * Only one process writes a topic. A second client (another process) that publishes starts from the topic's end;
     * the first client's next publish then finds the topic moved and fails with RawdataWriterConflictException,
     * writing nothing, and keeps failing. The second writes on, and readers see each message once, in order.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    @Test
    public void aSecondWriterMakesTheFirstFailAndTheTopicStaysWhole() throws InterruptedException {
        assumeTrue(clientsShareTheStore(), "the provider keeps a store per client");
        try (RawdataClient other = RawdataClient.create(configuration())) {
            client.producer(topic).publish(message("a"));
            awaitPublished(client, topic);
            other.producer(topic).publish(message("b"));
            awaitPublished(other, topic);
            RawdataProducer first = client.producer(topic);
            RawdataMessage c = message("c");
            RawdataWriterConflictException conflict = assertThrows(RawdataWriterConflictException.class, () -> { // NOSONAR java:S5778: either call may find the conflict, by design
                first.publish(c);
                awaitPublished(client, topic); // a buffering provider finds the conflict at the latest when it uploads
            });
            assertEquals(topic, conflict.topic());
            assertThrows(RawdataWriterConflictException.class, () -> client.producer(topic).publish(c), // NOSONAR java:S5778: the producer or its publish may refuse, by design
                    "the client keeps failing");
            other.producer(topic).publish(message("d"));
            awaitPublished(other, topic);
            try (RawdataConsumer consumer = other.consumer(topic)) {
                assertEquals(List.of("a", "b", "d"), readAll(consumer));
            }
            assertEquals("d", client.lastMessage(topic).position());
        }
    }

    /**
     * A second writer is found even when it publishes only a given id below the topic's greatest, which leaves the
     * topic's end where the first client wrote it.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    @Test
    public void aSecondWriterThatGivesALowerIdIsFoundToo() throws InterruptedException {
        assumeTrue(clientsShareTheStore(), "the provider keeps a store per client");
        UUID early = RawdataIds.generate(); // below every id generated for the first client's publishes
        try (RawdataClient other = RawdataClient.create(configuration())) {
            client.producer(topic).publish(message("a"));
            awaitPublished(client, topic);
            RawdataMessage lower = RawdataMessage.builder().id(early).position("b").put("v", new byte[]{1}).build();
            other.producer(topic).publish(lower);
            awaitPublished(other, topic);
            RawdataProducer first = client.producer(topic);
            RawdataMessage c = message("c");
            RawdataWriterConflictException conflict = assertThrows(RawdataWriterConflictException.class,
                    () -> publishAndAwait(first, c));
            assertEquals(topic, conflict.topic());
            try {
                client.close();
            } catch (RawdataWriterConflictException e) {
                // a buffering provider that found it at the upload reports it again for the window it set aside
            } finally {
                client = null;
            }
        }
    }

    /**
     * Publishes a message and waits until it is published, as {@link #awaitPublished} does.
     */
    private void publishAndAwait(RawdataProducer producer, RawdataMessage message) {
        producer.publish(message);
        awaitPublished(client, producer.topic());
    }

    /**
     * A writer that starts after another stopped (a restart) continues after the last message.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    @Test
    public void aNewWriterContinuesAfterTheLastMessage() throws InterruptedException {
        assumeTrue(clientsShareTheStore(), "the provider keeps a store per client");
        publish("a", "b");
        client.close();
        client = RawdataClient.create(configuration());
        publish("c");
        try (RawdataConsumer consumer = client.consumer(topic)) {
            assertEquals(List.of("a", "b", "c"), readAll(consumer));
        }
    }

    /**
     * A consumer in another client sees what the writer publishes, by waiting.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    public void aConsumerOfAnotherClientSeesWhatIsPublished() throws Exception {
        assumeTrue(clientsShareTheStore(), "the provider keeps a store per client");
        try (RawdataClient reader = RawdataClient.create(configuration()); RawdataConsumer consumer = reader.consumer(topic)) {
            CompletableFuture<RawdataMessage> received = consumer.receiveAsync();
            client.producer(topic).publish(message("a"));
            assertEquals("a", received.get(30, TimeUnit.SECONDS).position());
            assertEquals("a", reader.lastMessage(topic).position());
        }
    }

    /**
     * A publish whose batch is refused (a null message) writes nothing of the batch, and the writer goes on.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    @Test
    public void aRefusedBatchWritesNothing() throws InterruptedException {
        publish("a");
        try (RawdataProducer producer = client.producer(topic)) {
            RawdataMessage fine = message("b", 3);
            assertThrows(NullPointerException.class, () -> producer.publish(fine, null));
            assertEquals("a", client.lastMessage(topic).position());
            producer.publish(message("c"));
        }
        try (RawdataConsumer consumer = client.consumer(topic)) {
            assertEquals(List.of("a", "c"), readAll(consumer));
        }
    }

    /**
     * Many small publishes are all read, in order.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    @Test
    public void manySmallPublishesAreAllRead() throws InterruptedException {
        try (RawdataProducer producer = client.producer(topic)) {
            for (int i = 0; i < 200; i++) {
                producer.publish(message("m" + i));
            }
        }
        try (RawdataConsumer consumer = client.consumer(topic)) {
            List<String> read = new ArrayList<>();
            List<? extends RawdataMessage> batch;
            while (!(batch = consumer.receiveUpTo(500, Duration.ofSeconds(1))).isEmpty()) {
                batch.forEach(m -> read.add(m.position()));
            }
            List<String> expected = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                expected.add("m" + i);
            }
            assertEquals(expected, read);
        }
    }

    /**
     * Seek, a start at a position and a start at an id find their message among many publishes.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    @Test
    public void seekAndStartsFindTheirMessageAmongManyPublishes() throws InterruptedException {
        long base = System.currentTimeMillis() - 1_000_000;
        try (RawdataProducer producer = client.producer(topic)) {
            for (int i = 0; i < 100; i++) {
                producer.publish(RawdataMessage.builder().id(RawdataIds.beginningOf(base + 10L * i)).position("m" + i).build());
            }
        }
        try (RawdataConsumer consumer = client.consumer(topic)) {
            consumer.seek(base + 505);
            assertEquals("m51", consumer.receive(5, TimeUnit.SECONDS).position());
            consumer.seek(base + 990);
            assertEquals("m99", consumer.receive(5, TimeUnit.SECONDS).position());
            assertNull(consumer.receive(100, TimeUnit.MILLISECONDS));
            consumer.seek(base);
            assertEquals("m0", consumer.receive(5, TimeUnit.SECONDS).position());
        }
        try (RawdataConsumer consumer = client.consumer(topic, "m70", base + 700, Duration.ZERO)) {
            assertEquals("m71", consumer.receive(5, TimeUnit.SECONDS).position());
        }
        try (RawdataConsumer consumer = client.consumer(topic, RawdataIds.beginningOf(base + 300), true)) {
            assertEquals("m30", consumer.receive(5, TimeUnit.SECONDS).position());
        }
    }

    // ---- an interrupted thread

    /**
     * A thread whose interrupt flag is set (an application stopping a worker) calls the client like any other thread:
     * a restarted writer starts on the topic, publishes, closes its producer, waits for what it published and closes
     * the client; lastMessage, a consumer's seek and metadata read the store. The flag is kept for the application to
     * see.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    @Test
    public void anInterruptedThreadReadsAndWritesAndKeepsTheFlag() throws InterruptedException {
        assumeTrue(clientsShareTheStore(), "the provider keeps a store per client");
        publish("a");
        client.metadata(topic).put("k", new byte[]{1});
        awaitPublished(client, topic);
        RawdataClient restarted = RawdataClient.create(configuration());
        Thread.currentThread().interrupt();
        try {
            assertEquals("a", restarted.lastMessage(topic).position());
            assertArrayEquals(new byte[]{1}, restarted.metadata(topic).get("k"));
            restarted.metadata(topic).put("k", new byte[]{2});
            try (RawdataProducer producer = restarted.producer(topic)) {
                producer.publish(message("b"));
            }
            restarted.consumer(topic, "a", System.currentTimeMillis(), Duration.ofMinutes(1)).close();
            awaitPublished(restarted, topic);
            restarted.close();
            assertTrue(Thread.currentThread().isInterrupted(), "the flag is kept");
        } finally {
            Thread.interrupted();
            restarted.close();
        }
        try (RawdataConsumer consumer = client.consumer(topic)) {
            assertEquals(List.of("a", "b"), readAll(consumer));
        }
        assertArrayEquals(new byte[]{2}, client.metadata(topic).get("k"));
    }

    /**
     * A receive on an interrupted thread with nothing to read throws {@link InterruptedException}.
     *
     * @throws InterruptedException never: it is expected
     */
    @Test
    public void aReceiveOnAnInterruptedThreadThrowsInterruptedException() throws InterruptedException {
        try (RawdataConsumer consumer = client.consumer(topic)) {
            Thread.currentThread().interrupt();
            try {
                assertThrows(InterruptedException.class, () -> consumer.receive(30, TimeUnit.SECONDS));
            } finally {
                Thread.interrupted();
            }
        }
    }

    // ---- a store that does not exist

    /**
     * A client on a store that does not exist fails, at creation or on use, with a RawdataException; it never reports
     * an empty topic.
     */
    @Test
    public void aStoreThatDoesNotExistFails() {
        @Nullable Map<String, String> missing = missingStoreConfiguration();
        assumeTrue(missing != null, "the provider has no store that can be missing");
        RawdataClient broken;
        try {
            broken = RawdataClient.create(missing);
        } catch (RawdataException e) {
            return; // failing at creation is fine
        }
        try (broken) {
            assertThrows(RawdataException.class, () -> broken.lastMessage(topic));
            RawdataMetadataClient metadata = broken.metadata(topic);
            assertThrows(RawdataException.class, metadata::keys);
            assertThrows(RawdataException.class, () -> metadata.get("k"));
            byte[] value = {1};
            assertThrows(RawdataException.class, () -> metadata.put("k", value));
            assertThrows(RawdataException.class, () -> metadata.remove("k"), "removing never succeeds on a missing store");
            RawdataMessage a = message("a");
            assertThrows(RawdataException.class, () -> broken.producer(topic).publish(a)); // NOSONAR java:S5778: the producer or its publish may fail, by design
            try (RawdataConsumer consumer = broken.consumer(topic)) {
                assertThrows(RawdataException.class, () -> consumer.receive(5, TimeUnit.SECONDS));
            }
            long now = System.currentTimeMillis();
            Duration window = Duration.ofMinutes(1);
            RawdataException search = assertThrows(RawdataException.class,
                    () -> broken.cursorOf(topic, "p", true, now, window));
            assertFalse(search instanceof RawdataNoSuchPositionException,
                    "a missing store is not a missing position: " + search);
            try (RawdataConsumer consumer = broken.consumer(topic)) {
                // a seek only moves the consumer, in every provider; the read after it finds the store missing
                consumer.seek(now);
                assertThrows(RawdataException.class, () -> consumer.receive(5, TimeUnit.SECONDS));
            }
        }
    }

    // ---- a publish under way

    /**
     * A publish waiting for its turn behind another producer of the client writes nothing when its producer closes
     * meanwhile, and throws {@link RawdataClosedException}.
     *
     * @throws Exception on failure
     */
    @Test
    public void aPublishThatWaitedForItsTurnWritesNothingOnceItsProducerClosed() throws Exception {
        client.metadata(topic).put("created", new byte[0]);
        try (RawdataProducer first = client.producer(topic)) {
            @Nullable PublishHold hold = holdPublishes(client, topic);
            assumeTrue(hold != null, "the provider's publish waits on nothing a test can hold");
            CompletableFuture<Void> held;
            Thread waitsForItsTurn;
            CompletableFuture<Void> secondPublish = new CompletableFuture<>();
            RawdataProducer second = client.producer(topic); // closed by the test, while its publish waits
            try (hold) {
                held = CompletableFuture.runAsync(() -> first.publish(message("first", 1)));
                hold.awaitWaiting(); // the first publish has the client's turn and waits behind the hold
                waitsForItsTurn = new Thread(() -> {
                    try {
                        second.publish(message("second", 1));
                        secondPublish.complete(null);
                    } catch (RuntimeException e) {
                        secondPublish.completeExceptionally(e);
                    }
                }, "tck-second-publisher");
                waitsForItsTurn.start();
                awaitWaiting(waitsForItsTurn); // waits for its turn in the client
                second.close();
            } finally {
                second.close(); // also when a wait above failed; closing twice is a no-op
            }
            held.get(30, TimeUnit.SECONDS);
            ExecutionException failed = assertThrows(ExecutionException.class, () -> secondPublish.get(30, TimeUnit.SECONDS));
            assertInstanceOf(RawdataClosedException.class, failed.getCause());
            awaitPublished(client, topic);
            assertEquals("first", client.lastMessage(topic).position(), "the closed producer wrote nothing");
        }
    }

    /**
     * Closing the client while a publish waits behind the hold: the publish throws {@link RawdataClosedException} and
     * writes nothing.
     *
     * @throws Exception on failure
     */
    @Test
    public void closingTheClientDuringAPublishReportsItClosedAndWritesNothing() throws Exception {
        assumeTrue(clientsShareTheStore(), "the provider keeps a store per client");
        client.metadata(topic).put("created", new byte[0]);
        @Nullable PublishHold hold = holdPublishes(client, topic);
        assumeTrue(hold != null, "the provider's publish waits on nothing a test can hold");
        try (hold) {
            RawdataProducer producer = client.producer(topic);
            CompletableFuture<Void> publish = CompletableFuture.runAsync(() -> producer.publish(message("aborted", 1)));
            hold.awaitWaiting();
            client.close();
            ExecutionException failed = assertThrows(ExecutionException.class, () -> publish.get(30, TimeUnit.SECONDS));
            assertInstanceOf(RawdataClosedException.class, failed.getCause());
        }
        try (RawdataClient reader = RawdataClient.create(configuration())) {
            assertNull(reader.lastMessage(topic), "nothing was written");
        }
    }

    // ---- topic names

    /**
     * Topics whose names differ only by case are different topics, with their own messages and metadata.
     *
     * @throws InterruptedException if interrupted while waiting
     */
    @Test
    public void topicsDifferingOnlyByCaseStayApart() throws InterruptedException {
        String upper = topic + "-Case";
        String lower = topic + "-case";
        client.producer(upper).publish(message("upper"));
        client.producer(lower).publish(message("lower"));
        awaitPublished(client, upper);
        awaitPublished(client, lower);
        client.metadata(upper).put("k", new byte[]{1});
        client.metadata(lower).put("k", new byte[]{2});
        try (RawdataConsumer consumer = client.consumer(upper)) {
            assertEquals(List.of("upper"), readAll(consumer));
        }
        try (RawdataConsumer consumer = client.consumer(lower)) {
            assertEquals(List.of("lower"), readAll(consumer));
        }
        assertArrayEquals(new byte[]{1}, client.metadata(upper).get("k"));
        assertArrayEquals(new byte[]{2}, client.metadata(lower).get("k"));
    }

    /**
     * Invalid topic names are refused by every method that takes a topic.
     *
     * @param name an invalid name
     */
    @ParameterizedTest
    @ValueSource(strings = {"", "_leading-underscore", "..", "../escape", "a/b", "a b", "-leading-dash", ".hidden", "a\"; DROP TABLE x; --", "a$b", "a\\b",
            "this-name-is-far-too-long-0123456789-0123456789-0123456789-0123456789-0123456789-0123456789-0123456789"})
    public void invalidTopicNamesAreRefused(String name) {
        assertThrows(IllegalArgumentException.class, () -> client.producer(name));
        assertThrows(IllegalArgumentException.class, () -> client.consumer(name));
        assertThrows(IllegalArgumentException.class, () -> client.metadata(name));
        assertThrows(IllegalArgumentException.class, () -> client.lastMessage(name));
        UUID id = RawdataIds.generate();
        assertThrows(IllegalArgumentException.class, () -> client.cursorOf(name, id, true));
        assertThrows(IllegalArgumentException.class, () -> client.cursorOf(name, "p", true, 0, Duration.ZERO));
    }

    /**
     * Topic names at the edges of the rule work.
     *
     * @throws Exception on failure
     */
    @Test
    public void validTopicNamesAtTheEdgesWork() throws Exception {
        String longest = "a".repeat(100);
        for (String name : List.of("a", "Z9", "9-leading-digit", "a.b_c-d", longest)) {
            try (RawdataProducer producer = client.producer(name)) {
                producer.publish(message("p-" + name.length(), 1));
            }
            assertEquals("p-" + name.length(), client.lastMessage(name).position());
        }
    }

    // ---- closing

    /**
     * After close, the client refuses every operation, and close can be repeated.
     */
    @Test
    public void closedClientRefusesEverything() {
        client.close();
        client.close();
        assertTrue(client.isClosed());
        assertThrows(RawdataClosedException.class, () -> client.producer(topic));
        assertThrows(RawdataClosedException.class, () -> client.consumer(topic));
        assertThrows(RawdataClosedException.class, () -> client.metadata(topic));
        assertThrows(RawdataClosedException.class, () -> client.lastMessage(topic));
        UUID id = RawdataIds.generate();
        assertThrows(RawdataClosedException.class, () -> client.cursorOf(topic, id, true));
        assertThrows(RawdataClosedException.class, () -> client.cursorOf(topic, "p", true, 0, Duration.ZERO));
    }

    /**
     * Closing the client closes what it created.
     */
    @Test
    public void closingTheClientClosesItsProducersConsumersAndMetadata() {
        RawdataProducer producer = client.producer(topic);
        RawdataConsumer consumer = client.consumer(topic);
        RawdataMetadataClient metadata = client.metadata(topic);
        client.close();
        assertTrue(producer.isClosed());
        assertTrue(consumer.isClosed());
        RawdataMessage a = message("a", 1);
        assertThrows(RawdataClosedException.class, () -> producer.publish(a));
        assertThrows(RawdataClosedException.class, () -> consumer.receive(0, TimeUnit.SECONDS));
        assertThrows(RawdataClosedException.class, () -> consumer.seek(0));
        assertThrows(RawdataClosedException.class, metadata::keys);
        assertThrows(RawdataClosedException.class, () -> metadata.get("k"));
        assertThrows(RawdataClosedException.class, () -> metadata.put("k", new byte[1]));
        assertThrows(RawdataClosedException.class, () -> metadata.remove("k"));
    }

    /**
     * A closed producer refuses to publish, at once or asynchronously; the client and its other producers go on.
     *
     * @throws Exception on failure
     */
    @Test
    public void closedProducerRefusesToPublish() throws Exception {
        RawdataProducer producer = client.producer(topic);
        producer.close();
        producer.close();
        assertTrue(producer.isClosed());
        assertFalse(client.isClosed());
        RawdataMessage a = message("a", 1);
        assertThrows(RawdataClosedException.class, () -> producer.publish(a));
        @Nullable CompletableFuture<Void> published = null;
        try {
            published = producer.publishAsync(a);
        } catch (RawdataClosedException e) {
            // refusing at once is as good as a failed future
        }
        if (published != null) {
            assertClosed(published);
        }
        publish("b");
        assertEquals("b", client.lastMessage(topic).position());
    }

    /**
     * A closed consumer refuses to receive, even when messages are available.
     */
    @Test
    public void closedConsumerRefusesToReceive() {
        publish("a");
        RawdataConsumer consumer = client.consumer(topic);
        consumer.close();
        consumer.close();
        assertTrue(consumer.isClosed());
        assertThrows(RawdataClosedException.class, () -> consumer.receive(0, TimeUnit.SECONDS));
        assertThrows(RawdataClosedException.class, () -> consumer.seek(0));
    }

    /**
     * Closing a consumer wakes a receive that waits, which then throws.
     *
     * @throws Exception on failure
     */
    @Test
    public void closeWakesAWaitingReceive() throws Exception {
        RawdataConsumer consumer = client.consumer(topic);
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread receiver = new Thread(() -> {
            try {
                consumer.receive(60, TimeUnit.SECONDS);
            } catch (Throwable t) {
                thrown.set(t);
            }
        }, "tck-receiver");
        receiver.start();
        awaitWaiting(receiver);
        consumer.close();
        receiver.join(TimeUnit.SECONDS.toMillis(30));
        assertFalse(receiver.isAlive(), "receive must return after close");
        assertTrue(thrown.get() instanceof RawdataClosedException, "receive must throw RawdataClosedException, threw " + thrown.get());
    }

    /**
     * Closing the client wakes a receive that waits on one of its consumers, which then throws.
     *
     * @throws Exception on failure
     */
    @Test
    public void closingTheClientWakesAWaitingReceive() throws Exception {
        RawdataConsumer consumer = client.consumer(topic);
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread receiver = new Thread(() -> {
            try {
                consumer.receive(60, TimeUnit.SECONDS);
            } catch (Throwable t) {
                thrown.set(t);
            }
        }, "tck-receiver");
        receiver.start();
        awaitWaiting(receiver);
        client.close();
        receiver.join(TimeUnit.SECONDS.toMillis(30));
        assertFalse(receiver.isAlive(), "receive must return after the client closes");
        assertTrue(thrown.get() instanceof RawdataClosedException, "receive must throw RawdataClosedException, threw " + thrown.get());
    }

    /**
     * Waits until a thread waits, so that what the test does next happens while its receive runs, not before it
     * starts. The wait seen may be the receive's poll or another wait inside it (a provider's connection pool); closing
     * must wake either.
     */
    private static void awaitWaiting(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (thread.getState() != Thread.State.TIMED_WAITING && thread.getState() != Thread.State.WAITING) {
            assertTrue(thread.isAlive() && System.nanoTime() < deadline, "the thread never waited: " + thread.getState());
            thread.join(10); // returns at once if the thread ends
        }
    }

    /**
     * Closing the consumer completes a pending asynchronous receive exceptionally.
     *
     * @throws Exception on failure
     */
    @Test
    public void closingTheConsumerFailsAPendingReceiveAsync() throws Exception {
        RawdataConsumer consumer = client.consumer(topic);
        CompletableFuture<RawdataMessage> pending = consumer.receiveAsync();
        consumer.close();
        assertClosed(pending);
    }

    /**
     * Closing the client completes a pending asynchronous receive exceptionally, and asynchronous calls after the
     * close fail.
     *
     * @throws Exception on failure
     */
    @Test
    public void closingTheClientFailsAsynchronousCalls() throws Exception {
        RawdataConsumer consumer = client.consumer(topic);
        RawdataProducer producer = client.producer(topic);
        CompletableFuture<RawdataMessage> pending = consumer.receiveAsync();
        client.close();
        assertClosed(pending);
        RawdataMessage message = message("a", 1);
        CompletableFuture<Void> published;
        try {
            published = producer.publishAsync(message);
        } catch (RawdataClosedException e) {
            return; // refusing at once is as good as a failed future
        }
        assertClosed(published);
    }

    /**
     * A closed consumer refuses a batch receive.
     */
    @Test
    public void closedConsumerRefusesABatchReceive() {
        RawdataConsumer consumer = client.consumer(topic);
        consumer.close();
        assertThrows(RawdataClosedException.class, () -> consumer.receiveUpTo(10, Duration.ZERO));
    }

    private static void assertClosed(CompletableFuture<?> future) throws InterruptedException {
        try {
            future.get(30, TimeUnit.SECONDS);
            throw new AssertionError("the future must fail with RawdataClosedException, it completed");
        } catch (ExecutionException e) {
            assertTrue(e.getCause() instanceof RawdataClosedException, "expected RawdataClosedException, got " + e.getCause());
        } catch (TimeoutException e) {
            throw new AssertionError("the future must fail with RawdataClosedException, it did not complete", e);
        }
    }

    // ---- copying and batches

    /**
     * {@link RawdataCopy} copies a topic of this provider to another topic, keeping the ids and the order.
     *
     * @throws Exception on failure
     */
    @Test
    public void copyKeepsIdsAndOrder() throws Exception {
        for (int i = 0; i < 40; i++) {
            publish("m" + i);
        }
        String target = topic + "-copy";
        try (RawdataConsumer from = client.consumer(topic); RawdataProducer to = client.producer(target)) {
            assertEquals(40, RawdataCopy.copy(from, to, 7, Duration.ZERO));
        }
        List<RawdataMessage> source = new ArrayList<>();
        List<RawdataMessage> copy = new ArrayList<>();
        try (RawdataConsumer consumer = client.consumer(topic)) {
            source.addAll(consumer.receiveUpTo(1000, Duration.ofSeconds(1)));
        }
        try (RawdataConsumer consumer = client.consumer(target)) {
            copy.addAll(consumer.receiveUpTo(1000, Duration.ofSeconds(1)));
        }
        assertEquals(40, source.size());
        assertEquals(source, copy);
    }

    /**
     * A batch receive returns at most the number asked for, in order, and continues where it stopped.
     *
     * @throws Exception on failure
     */
    @Test
    public void receiveUpToReturnsAtMostTheNumberAskedFor() throws Exception {
        publish("a", "b", "c", "d", "e");
        try (RawdataConsumer consumer = client.consumer(topic)) {
            assertEquals(List.of("a", "b"), consumer.receiveUpTo(2, Duration.ofSeconds(5)).stream().map(RawdataMessage::position).toList());
            assertEquals(List.of("c", "d", "e"), consumer.receiveUpTo(10, Duration.ofSeconds(5)).stream().map(RawdataMessage::position).toList());
            assertEquals(List.of(), consumer.receiveUpTo(10, Duration.ofMillis(100)));
        }
    }

    /**
     * Every id a provider assigns is a UUIDv7, and its time is when it was published.
     */
    @Test
    public void assignedIdsAreUuidV7() {
        long before = System.currentTimeMillis();
        publish("a");
        long after = System.currentTimeMillis();
        RawdataMessage last = client.lastMessage(topic);
        assertTrue(RawdataIds.isValid(last.id()));
        assertTrue(before <= last.timestamp() && last.timestamp() <= after);
    }

    /**
     * Waits for the clock to pass the current millisecond: every id made before the call has an earlier time than
     * the one returned, and every id made after it a time at or after it.
     */
    private static long nextMillisecond() {
        long now = System.currentTimeMillis();
        long next;
        while ((next = System.currentTimeMillis()) <= now) {
            Thread.onSpinWait();
        }
        return next;
    }
}

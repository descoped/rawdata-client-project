package io.descoped.rawdata.provider.avro;

import io.descoped.rawdata.api.RawdataDuplicateIdException;
import io.descoped.rawdata.api.RawdataConsumer;
import io.descoped.rawdata.api.RawdataClosedException;
import io.descoped.rawdata.api.RawdataException;
import io.descoped.rawdata.api.RawdataIds;
import io.descoped.rawdata.api.RawdataMessage;
import io.descoped.rawdata.api.RawdataProducer;
import io.descoped.rawdata.api.RawdataWriterConflictException;
import io.descoped.rawdata.api.spi.RawdataLimits;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * The upload window's failure paths, which a real store cannot be made to hit on cue: a store whose uploads wait for
 * the test, then fail or find their segment taken.
 */
@Timeout(60)
class AvroTopicWriterTest {

    @TempDir
    Path folder;

    /**
     * A store in memory whose uploads can be held back, failed or refused.
     */
    static final class GatedStore implements AvroStore {

        enum Outcome { CREATE, CREATE_THEN_FAIL, FAIL, ERROR, TAKEN }

        final Map<String, byte[]> segments = new ConcurrentHashMap<>();
        volatile boolean errorOnExists;
        volatile boolean failOnClose;
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch uploading = new CountDownLatch(1);
        final CountDownLatch stored = new CountDownLatch(1); // a segment was put
        volatile Outcome outcome = Outcome.CREATE;
        volatile String failingTopic; // uploads of this topic fail, whatever the outcome
        final AtomicInteger failedCreates = new AtomicInteger();
        final AtomicInteger largestRead = new AtomicInteger(); // the largest range read of a segment
        volatile boolean gated;
        volatile boolean gatedAfterCreate; // the segment is stored, the upload not yet done
        volatile String slowTopic; // looking up this topic's segments waits for slowRelease
        final CountDownLatch slowEntered = new CountDownLatch(1);
        final CountDownLatch slowRelease = new CountDownLatch(1);
        final Map<Long, CountDownLatch> holds = new ConcurrentHashMap<>(); // the upload of a segment waits for its latch
        final CountDownLatch held = new CountDownLatch(1); // an upload waits for its hold

        @Override
        public boolean create(String topic, long segment, byte[] content) throws IOException {
            uploading.countDown();
            if (topic.equals(failingTopic)) {
                failedCreates.incrementAndGet();
                throw new IOException("test: no permission on this topic's prefix");
            }
            if (gated) {
                await(release);
            }
            CountDownLatch hold = holds.get(segment);
            if (hold != null) {
                held.countDown();
                await(hold);
            }
            switch (outcome) {
                case FAIL:
                    throw new IOException("the store is down");
                case ERROR:
                    throw new OutOfMemoryError("test: no memory for the upload");
                case TAKEN:
                    return false;
                case CREATE_THEN_FAIL:
                    segments.putIfAbsent(topic + "/" + segment, content.clone());
                    throw new IOException("test: stored, then the process crashed before it knew");
                default:
                    byte[] before = segments.putIfAbsent(topic + "/" + segment, content.clone());
                    stored.countDown();
                    if (gatedAfterCreate) {
                        await(release);
                    }
                    return before == null || Arrays.equals(before, content);
            }
        }

        private static void await(CountDownLatch latch) throws IOException {
            try {
                latch.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
            }
        }

        @Override
        public Optional<Segment> open(String topic, long segment) {
            byte[] content = segments.get(topic + "/" + segment);
            if (content == null) {
                return Optional.empty();
            }
            return Optional.of(new Segment() {
                @Override
                public long size() {
                    return content.length;
                }

                @Override
                public byte[] read(long offset, int length) {
                    largestRead.accumulateAndGet(length, Math::max);
                    return Arrays.copyOfRange(content, (int) offset, (int) Math.min(content.length, offset + length));
                }
            });
        }

        @Override
        public boolean exists(String topic, long segment) throws IOException {
            if (errorOnExists) {
                throw new OutOfMemoryError("test: no memory to look for the segment");
            }
            if (topic.equals(slowTopic)) {
                slowEntered.countDown();
                await(slowRelease);
            }
            return segments.containsKey(topic + "/" + segment);
        }

        @Override
        public Set<String> metadataNames(String topic) {
            return new TreeSet<>();
        }

        @Override
        public Optional<byte[]> readMetadata(String topic, String name) {
            return Optional.empty();
        }

        @Override
        public void writeMetadata(String topic, String name, byte[] value) {
            // not used
        }

        @Override
        public void deleteMetadata(String topic, String name) {
            // not used
        }

        @Override
        public void close() {
            if (failOnClose) {
                throw new IllegalStateException("test: the store's client failed to close");
            }
        }
    }

    private AvroRawdataClient client(GatedStore store, long maxBytes, int maxPending) {
        return new AvroRawdataClient(store, new AvroUploadWindow(folder, 3600, maxBytes, 64, maxPending, 30, 16, 3, 30), RawdataLimits.DEFAULT, 10);
    }

    private AvroRawdataClient client(GatedStore store, long maxBytes, int maxPending, int breakerFailures, long breakerOpenSeconds) {
        return new AvroRawdataClient(store, new AvroUploadWindow(folder, 3600, maxBytes, 64, maxPending, 30, 16, breakerFailures,
                breakerOpenSeconds), RawdataLimits.DEFAULT, 10);
    }

    /**
     * An outage: uploads fail until the circuit breaker opens; while it is open and the topic's waiting windows are as
     * many as may wait, a publish fails fast and writes nothing, and a flush fails fast; nothing is lost. When the
     * store is back, the next trial succeeds, the breaker closes, and every window is uploaded, in order, by the same
     * writer, which never failed.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void anOutageOpensTheBreakerPublishesFailFastAndEverythingIsUploadedWhenTheStoreIsBack() throws Exception {
        GatedStore store = new GatedStore();
        store.outcome = GatedStore.Outcome.FAIL;
        try (AvroRawdataClient client = client(store, 4000, 2, 2, 1)) {
            RawdataProducer producer = client.producer("t");
            producer.publish(message("a", 5000)); // sealed at once: its upload fails
            producer.publish(message("b", 5000));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (client.breaker().state() == AvroCircuitBreaker.State.CLOSED) {
                assertTrue(System.nanoTime() < deadline, "the breaker opens after two failed uploads");
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            }
            RawdataMessage c = message("c", 1);
            RawdataException refused = assertThrows(RawdataException.class, () -> producer.publish(c));
            assertTrue(refused.getMessage().contains("unavailable"), refused.getMessage());
            assertThrows(RawdataException.class, () -> client.flush("t"), "a flush fails fast while the breaker is open");
            assertEquals(List.of("0000000000000000000.sealed.avro", "0000000000000000001.sealed.avro"), files(),
                    "the refused publish wrote nothing; the windows wait on disk");
            assertTrue(store.segments.isEmpty());

            store.outcome = GatedStore.Outcome.CREATE; // the store is back
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (store.segments.size() < 2) {
                assertTrue(System.nanoTime() < deadline, "the trial succeeds and the windows are uploaded");
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            }
            assertEquals(AvroCircuitBreaker.State.CLOSED, client.breaker().state());
            producer.publish(c); // the same writer goes on
            client.flush("t");
            assertEquals(Set.of("t/0", "t/1", "t/2"), store.segments.keySet());
            assertEquals(List.of("a", "b", "c"), positions(client, "t"));
        }
    }

    /**
     * One topic whose uploads keep failing, while another topic of the client uploads: the other topic's successes
     * keep the client's breaker closed, so the failing topic counts its own failures in a row and fails fast just the
     * same: its flush throws and a publish over its waiting windows is refused, writing nothing. The other topic is not
     * held back.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aTopicWhoseUploadsKeepFailingFailsFastWhileOtherTopicsUpload() throws Exception {
        GatedStore store = new GatedStore();
        store.failingTopic = "t";
        try (AvroRawdataClient client = client(store, 4000, 2, 3, 1)) {
            RawdataProducer failing = client.producer("t");
            RawdataProducer working = client.producer("u");
            failing.publish(message("a", 5000));
            failing.publish(message("b", 5000));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            RawdataException flushed = null;
            while (flushed == null) {
                working.publish(message("u", 5000)); // successes in between keep the client's breaker closed
                client.flush("u");
                try {
                    client.flush("t");
                } catch (RawdataException e) {
                    flushed = e;
                }
                assertTrue(System.nanoTime() < deadline, "the failing topic's flush fails fast");
            }
            assertTrue(flushed.getMessage().contains("failed in a row"), flushed.getMessage());
            assertEquals(AvroCircuitBreaker.State.CLOSED, client.breaker().state(), "the store works for other topics");
            RawdataMessage c = message("c", 1);
            assertThrows(RawdataException.class, () -> failing.publish(c), "over its waiting windows: refused");
            assertEquals(List.of("0000000000000000000.sealed.avro", "0000000000000000001.sealed.avro"), files());

            // held back by its own failures, the topic keeps trying, but no longer counts toward the client's breaker
            int failedSoFar = store.failedCreates.get();
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (store.failedCreates.get() < failedSoFar + 3) {
                assertTrue(System.nanoTime() < deadline, "the held-back topic tries again");
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            }
            assertEquals(AvroCircuitBreaker.State.CLOSED, client.breaker().state(), "a held-back topic's failures");
            working.publish(message("u2", 5000));
            client.flush("u"); // the working topic is never held back by the failing one

            store.failingTopic = null; // the permission is back
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!store.segments.containsKey("t/1")) {
                assertTrue(System.nanoTime() < deadline, "the waiting windows are uploaded");
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            }
            failing.publish(c);
            client.flush("t");
            assertEquals(List.of("a", "b", "c"), positions(client, "t"));
        }
    }

    /**
     * Closing the client while the breaker is half open, its trial upload still running, throws and keeps the windows
     * on disk for the next writer, which uploads them.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void closingWhileTheBreakerIsHalfOpenKeepsTheWindowsForTheNextWriter() throws Exception {
        GatedStore store = new GatedStore();
        store.outcome = GatedStore.Outcome.FAIL;
        AvroRawdataClient client = client(store, 4000, 4, 1, 1);
        client.producer("t").publish(message("a", 5000));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (client.breaker().state() != AvroCircuitBreaker.State.OPEN) {
            assertTrue(System.nanoTime() < deadline, "the breaker opens");
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
        store.gated = true; // the trial waits in the store
        store.outcome = GatedStore.Outcome.CREATE;
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (client.breaker().state() != AvroCircuitBreaker.State.HALF_OPEN) {
            assertTrue(System.nanoTime() < deadline, "the trial starts");
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
        assertThrows(RawdataException.class, client::close, "the window was not uploaded");
        store.release.countDown();
        store.gated = false;
        try (AvroRawdataClient next = client(store, 4000, 4)) {
            next.producer("t"); // the next writer uploads what was left
            assertEquals(List.of("a"), positions(next, "t"));
        }
    }

    private static List<String> positions(AvroRawdataClient client, String topic) throws InterruptedException {
        List<String> read = new ArrayList<>();
        try (RawdataConsumer consumer = client.consumer(topic)) {
            RawdataMessage message;
            while ((message = consumer.receive(1, TimeUnit.SECONDS)) != null) {
                read.add(message.position());
            }
        }
        return read;
    }

    private static RawdataMessage message(String position, int size) {
        return RawdataMessage.builder().position(position).put("payload", new byte[size]).build();
    }

    private List<String> leftoverPositions() throws IOException {
        List<String> windows = files();
        assertEquals(1, windows.size(), "one open window: " + windows);
        AvroSegments.Leftover leftover = AvroSegments.readLeftover(folder.resolve("t").resolve(windows.get(0)));
        return leftover.messages().stream().map(RawdataMessage::position).toList();
    }

    private List<String> files() throws IOException {
        try (Stream<Path> files = Files.list(folder.resolve("t"))) {
            return files.map(file -> file.getFileName().toString()).filter(name -> !name.equals(".lock")).sorted().toList();
        }
    }

    /**
     * A message with a generated id is seen once its segment is stored, while the writer still counts the window as
     * waiting for upload. Published again then, it is a no-op; a different message under its id is refused.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aGeneratedIdSeenWhileItsUploadFinishesIsComparedWithTheStoredMessage() throws Exception {
        GatedStore store = new GatedStore();
        store.gatedAfterCreate = true;
        try (AvroRawdataClient client = client(store, 4000, 4)) {
            RawdataProducer producer = client.producer("t");
            producer.publish(message("large", 5000)); // over the size: sealed, uploaded, the upload not yet done
            assertTrue(store.stored.await(10, TimeUnit.SECONDS));
            RawdataMessage seen = client.lastMessage("t");
            assertEquals("large", seen.position());
            producer.publish(seen);
            RawdataMessage other = RawdataMessage.builder().id(seen.id()).position("other").build();
            assertThrows(RawdataDuplicateIdException.class, () -> producer.publish(other));
            store.release.countDown();
            client.flush("t");
            assertEquals(1, store.segments.size(), "nothing more was written");
        }
    }

    /**
     * An upload that fails with an {@link Error} (out of memory) fails the writer: a flush waiting for the upload
     * returns with the failure instead of waiting for ever, and later publishes fail.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void anErrorInAnUploadFailsTheWriterAndWakesTheWaiters() throws Exception {
        GatedStore store = new GatedStore();
        store.outcome = GatedStore.Outcome.ERROR;
        AvroRawdataClient client = client(store, 4000, 4);
        RawdataProducer producer = client.producer("t");
        producer.publish(message("large", 5000)); // over the size: sealed and uploaded
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> flushed = executor.submit(() -> client.flush("t"));
            ExecutionException failed = assertThrows(ExecutionException.class, () -> flushed.get(10, TimeUnit.SECONDS));
            assertInstanceOf(RawdataException.class, failed.getCause());
            RawdataMessage after = message("after", 1);
            assertThrows(RawdataException.class, () -> producer.publish(after));
        } finally {
            executor.shutdownNow();
        }
        assertThrows(RawdataException.class, client::close);
        assertEquals(List.of("0000000000000000000.sealed.avro"), files(), "kept for the next writer");
    }

    /**
     * A call that fails while it is written fails the writer: only the calls before it stay on disk, and nothing of
     * it is written by a later block. Avro's writer is closed under the window here, so the next append throws, as
     * Avro does on a failure in the middle of a call.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aCallThatFailsWhileItIsWrittenFailsTheWriter() throws Exception {
        GatedStore store = new GatedStore();
        AvroRawdataClient client = client(store, 1 << 20, 4);
        RawdataProducer producer = client.producer("t");
        producer.publish(message("a", 1));
        closeTheOpenWindowsAvroWriter(client.writer("t"));
        RawdataMessage b = message("b", 1);
        RuntimeException failed = assertThrows(RuntimeException.class, () -> producer.publish(b));
        assertFalse(failed instanceof RawdataException, "the cause itself: " + failed);
        RawdataMessage c = message("c", 1);
        assertThrows(RawdataException.class, () -> producer.publish(c), "the writer is failed");
        assertThrows(RawdataException.class, client::close);
        assertEquals(List.of("a"), leftoverPositions(), "only the call before is on disk");
        assertEquals(Set.of(), store.segments.keySet());
    }

    /**
     * A full disk fails the writer. Once the disk has room again, the client's next producer of the topic gets a new
     * writer, which uploads the window the failed one left, while the failed one's upload of it still runs. The topic
     * then holds what was uploaded before, what was recovered and what the new producer publishes, each once, in order,
     * and nothing is left on disk. The producer that had the failed writer keeps failing. A new producer while the disk
     * is still full fails, and the failed writer stays the topic's: a flush still reports the window left on disk.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aNewProducerReplacesAWriterThatADiskFailureFailed() throws Exception {
        GatedStore store = new GatedStore();
        CountDownLatch hold = new CountDownLatch(1);
        try (AvroRawdataClient client = client(store, 4000, 4)) { // above the Avro header
            RawdataProducer first = client.producer("t");
            first.publish(message("a", 5000)); // over the size: sealed and uploaded as segment 0
            client.flush("t");
            store.holds.put(1L, hold);
            first.publish(message("b", 5000)); // segment 1: sealed, its upload waits
            assertTrue(store.held.await(10, TimeUnit.SECONDS));
            Path topicFolder = folder.resolve("t");
            assertTrue(topicFolder.toFile().setWritable(false));
            try {
                assumeFalse(Files.isWritable(topicFolder), "this user writes to read-only folders");
                RawdataMessage c = message("c", 1);
                RawdataException failed = assertThrows(RawdataException.class, () -> first.publish(c),
                        "no file for the next window: the disk is full");
                assertTrue(failed.getMessage().startsWith("Writing the upload window of topic t failed"), failed.getMessage());
                store.holds.remove(1L);
                RawdataException starting = assertThrows(RawdataException.class, () -> client.producer("t"),
                        "the new writer uploads segment 1, but can't remove its window");
                assertTrue(starting.getMessage().startsWith("Recovering the buffer of topic t"), starting.getMessage());
                RawdataException flushing = assertThrows(RawdataException.class, () -> client.flush("t"));
                assertTrue(flushing.getMessage().startsWith("The writer of topic t failed"), flushing.getMessage());
            } finally {
                assertTrue(topicFolder.toFile().setWritable(true));
            }
            store.holds.remove(1L);
            RawdataProducer second = client.producer("t"); // a new writer: finds segment 1 stored, removes its window
            hold.countDown(); // the failed writer's upload finds segment 1 stored with its bytes, and leaves it
            second.publish(message("d", 1));
            client.flush("t");
            assertEquals(List.of("a", "b", "d"), positions(client, "t"));
            RawdataMessage e = message("e", 1);
            assertThrows(RawdataException.class, () -> first.publish(e), "the producer that had the failed writer");
            assertThrows(RawdataException.class, first::close);
            second.close();
        }
        assertEquals(Set.of("t/0", "t/1", "t/2"), store.segments.keySet());
        assertEquals(List.of(), files(), "nothing is left on disk");
    }

    /**
     * A writer that found another process writing the topic is not replaced: a new producer of the topic fails with
     * {@link RawdataWriterConflictException} too, and the window set aside stays.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aWriterThatFoundAnotherWriterIsNotReplaced() throws Exception {
        GatedStore store = new GatedStore();
        store.outcome = GatedStore.Outcome.TAKEN;
        try (AvroRawdataClient client = client(store, 4000, 4)) { // above the Avro header
            RawdataProducer first = client.producer("t");
            first.publish(message("a", 5000)); // sealed; its segment is found taken
            assertThrows(RawdataWriterConflictException.class, () -> client.flush("t"));
            store.outcome = GatedStore.Outcome.CREATE;
            RawdataProducer second = client.producer("t");
            RawdataMessage b = message("b", 1);
            assertThrows(RawdataWriterConflictException.class, () -> second.publish(b));
        }
        assertEquals(List.of("0000000000000000000.sealed.avro.invalid"), files());
        assertEquals(Set.of(), store.segments.keySet());
    }

    private static void closeTheOpenWindowsAvroWriter(AvroTopicWriter writer) throws Exception {
        Field current = AvroTopicWriter.class.getDeclaredField("current");
        current.setAccessible(true);
        Object window = current.get(writer);
        Field avro = window.getClass().getDeclaredField("writer");
        avro.setAccessible(true);
        ((java.io.Closeable) avro.get(window)).close(); // writes what it holds: the calls before, ended blocks
    }

    /**
     * An {@link Error} from the store when a window opens fails the writer and reaches the caller; later calls fail
     * with the writer's failure.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void anErrorWhenAWindowOpensFailsTheWriter() throws Exception {
        GatedStore store = new GatedStore();
        AvroRawdataClient client = client(store, 1 << 20, 4);
        RawdataProducer producer = client.producer("t");
        store.errorOnExists = true;
        RawdataMessage a = message("a", 1);
        assertThrows(OutOfMemoryError.class, () -> producer.publish(a));
        store.errorOnExists = false;
        RawdataMessage b = message("b", 1);
        RawdataException failed = assertThrows(RawdataException.class, () -> producer.publish(b));
        assertInstanceOf(OutOfMemoryError.class, failed.getCause().getCause(), "the writer's failure carries the Error");
        client.close(); // the failure was reported and nothing was written: closing does not throw it again
        assertTrue(client.isClosed());
    }

    /**
     * Closing a client whose uploads of two topics keep failing (the circuit breaker opens), and whose store fails to
     * close, throws the first failure, with the others suppressed in it, and still stops the client: it is closed, and
     * its folder locks are released.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void closingAfterTwoFailedTopicsThrowsTheFirstWithTheOtherSuppressed() throws Exception {
        GatedStore store = new GatedStore();
        store.outcome = GatedStore.Outcome.FAIL;
        AvroRawdataClient client = client(store, 4000, 4);
        client.producer("t").publish(message("large", 5000)); // sealed; its upload fails
        client.producer("u").publish(message("large", 5000));
        store.failOnClose = true;
        RawdataException closing = assertThrows(RawdataException.class, client::close);
        assertEquals(2, closing.getSuppressed().length, "the other topic's failure, and the store's");
        assertInstanceOf(IllegalStateException.class, closing.getSuppressed()[1]);
        store.failOnClose = false;
        assertTrue(client.isClosed());
        store.outcome = GatedStore.Outcome.CREATE;
        try (AvroRawdataClient next = client(store, 4000, 4)) {
            next.producer("t"); // the folder lock was released, and the window is uploaded
            next.producer("u");
        }
        assertEquals(Set.of("t/0", "u/0"), store.segments.keySet());
    }

    /**
     * Uploads that keep failing while a newer window is open: closing throws and keeps both windows on disk, sealed,
     * for the next writer.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aFailedUploadKeepsTheOpenWindowSealedToo() throws Exception {
        GatedStore store = new GatedStore();
        store.gated = true;
        store.outcome = GatedStore.Outcome.FAIL;
        AvroRawdataClient client = client(store, 4000, 4); // above the Avro header
        RawdataProducer producer = client.producer("t");
        producer.publish(message("large", 5000)); // over the size: sealed, its upload waits
        assertTrue(store.uploading.await(10, TimeUnit.SECONDS));
        producer.publish(message("small", 1)); // a new window, open
        store.release.countDown();
        assertThrows(RawdataException.class, client::close);
        assertEquals(List.of("0000000000000000000.sealed.avro", "0000000000000000001.sealed.avro"), files());
    }

    /**
     * An upload that finds its segment taken is another writer: the windows not uploaded, the open one too, are set
     * aside, and closing reports the conflict.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aTakenSegmentSetsAsideEveryWindow() throws Exception {
        GatedStore store = new GatedStore();
        store.gated = true;
        store.outcome = GatedStore.Outcome.TAKEN;
        AvroRawdataClient client = client(store, 4000, 4); // above the Avro header
        RawdataProducer producer = client.producer("t");
        producer.publish(message("large", 5000));
        assertTrue(store.uploading.await(10, TimeUnit.SECONDS));
        producer.publish(message("small", 1)); // a new window, open
        store.release.countDown();
        assertThrows(RawdataWriterConflictException.class, client::close);
        // The open window is set aside open or sealed, as the close and the failed upload happen to meet.
        List<String> files = files();
        assertEquals(2, files.size(), files.toString());
        assertTrue(files.get(0).startsWith("0000000000000000000.") && files.get(1).startsWith("0000000000000000001."), files.toString());
        assertTrue(files.stream().allMatch(name -> name.endsWith(".avro.invalid")), files.toString());
    }

    /**
     * When as many sealed windows wait for upload as {@code avro-file.max.pending-uploads} allows, a publish waits
     * until one is uploaded.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aPublishWaitsWhileTooManyWindowsWaitForUpload() throws Exception {
        GatedStore store = new GatedStore();
        store.gated = true;
        try (AvroRawdataClient client = client(store, 1, 1)) {
            RawdataProducer producer = client.producer("t");
            producer.publish(message("a", 1)); // sealed; its upload waits
            assertTrue(store.uploading.await(10, TimeUnit.SECONDS));
            Thread second = new Thread(() -> producer.publish(message("b", 1)));
            second.start();
            second.join(300);
            assertTrue(second.isAlive(), "waits for the upload before it");
            store.release.countDown();
            second.join(TimeUnit.SECONDS.toMillis(10));
            assertFalse(second.isAlive());
            client.flush("t");
            assertEquals(2, store.segments.size());
        }
    }

    /**
     * A thread with its interrupt flag set waits for room among the pending uploads like any other, and keeps the flag.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void anInterruptedPublishWaitsWhileTooManyWindowsWaitForUpload() throws Exception {
        GatedStore store = new GatedStore();
        store.gated = true;
        try (AvroRawdataClient client = client(store, 1, 1)) {
            RawdataProducer producer = client.producer("t");
            producer.publish(message("a", 1)); // sealed; its upload waits
            assertTrue(store.uploading.await(10, TimeUnit.SECONDS));
            boolean[] keptTheFlag = new boolean[1];
            Thread second = new Thread(() -> {
                Thread.currentThread().interrupt();
                producer.publish(message("b", 1));
                keptTheFlag[0] = Thread.currentThread().isInterrupted();
            });
            second.start();
            second.join(300);
            assertTrue(second.isAlive(), "waits for the upload before it");
            store.release.countDown();
            second.join(TimeUnit.SECONDS.toMillis(10));
            assertFalse(second.isAlive());
            assertTrue(keptTheFlag[0], "the interrupt is kept");
            client.flush("t");
            assertEquals(2, store.segments.size());
        }
    }

    /**
     * A thread with its interrupt flag set closes a producer like any other: it waits for the upload, and keeps the
     * flag; nothing is left on disk.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void anInterruptedCloseWaitsForTheUpload() throws Exception {
        GatedStore store = new GatedStore();
        store.gated = true;
        try (AvroRawdataClient client = client(store, 1 << 20, 4)) {
            RawdataProducer producer = client.producer("t");
            producer.publish(message("a", 1));
            Thread closing = Thread.currentThread();
            Thread releaser = new Thread(() -> {
                try {
                    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    if (store.uploading.await(10, TimeUnit.SECONDS)) {
                        while (closing.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < end) {
                            Thread.onSpinWait(); // until the close waits for the upload
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    store.release.countDown();
                }
            });
            releaser.start();
            Thread.currentThread().interrupt();
            try {
                producer.close();
                assertTrue(Thread.currentThread().isInterrupted(), "the interrupt is kept");
            } finally {
                Thread.interrupted();
                releaser.join();
            }
            assertEquals(Set.of("t/0"), store.segments.keySet());
        }
        assertEquals(List.of(), files());
    }

    /**
     * Closing a producer waits at most {@code avro-file.close-timeout-seconds} for the uploads; the uploads go on, and
     * the client can still publish. Closing the client waits as long, then stops; the window stays on disk and the
     * next writer uploads it.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void closingWaitsAtMostTheCloseTimeout() throws Exception {
        GatedStore store = new GatedStore();
        store.gated = true;
        AvroRawdataClient client = new AvroRawdataClient(store, new AvroUploadWindow(folder, 3600, 1 << 20, 64, 4, 1, 16, 3, 30), RawdataLimits.DEFAULT, 10);
        RawdataProducer producer = client.producer("t");
        producer.publish(message("a", 1));
        long started = System.nanoTime();
        RawdataException timedOut = assertThrows(RawdataException.class, producer::close);
        assertTrue(timedOut.getMessage().contains("timed out"), timedOut.getMessage());
        client.producer("t").publish(message("b", 1)); // the writer goes on

        RawdataException closing = assertThrows(RawdataException.class, client::close);
        assertTrue(closing.getMessage().contains("timed out"), closing.getMessage());
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) < 10, "bounded by the timeout");
        store.release.countDown();
        List<String> left = files();
        assertTrue(left.contains("0000000000000000001.sealed.avro"), left.toString()); // never uploaded

        GatedStore after = new GatedStore();
        after.segments.putAll(store.segments);
        try (AvroRawdataClient next = client(after, 1 << 20, 4)) {
            next.producer("t").publish(message("c", 1));
            next.flush("t");
        }
        assertEquals(List.of(), files(), "the next writer uploaded what was left");
    }

    /**
     * Closing the client is not held up by a publish that waits for room among the pending uploads while it holds the
     * topic's publish lock: the publish queues its window at once when the client closes, and the close waits at most
     * its timeout. The windows stay on disk for the next writer.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void closingTheClientIsNotHeldUpByAPublishWaitingForRoom() throws Exception {
        GatedStore store = new GatedStore();
        store.gated = true;
        AvroRawdataClient client = new AvroRawdataClient(store, new AvroUploadWindow(folder, 3600, 1, 64, 1, 1, 16, 3, 30),
                RawdataLimits.DEFAULT, 10);
        try {
            RawdataProducer producer = client.producer("t");
            producer.publish(message("a", 1)); // sealed; its upload waits
            assertTrue(store.uploading.await(10, TimeUnit.SECONDS));
            // sealed; waits for room, holding the publish lock
            Thread second = new Thread(() -> producer.publish(message("b", 1)));
            second.start();
            awaitWaiting(second);
            AtomicReference<Throwable> closed = new AtomicReference<>();
            Thread closing = new Thread(() -> {
                try {
                    client.close();
                } catch (Throwable e) { // NOSONAR: the test thread's outcome, checked below
                    closed.set(e);
                }
            });
            closing.start();
            closing.join(TimeUnit.SECONDS.toMillis(10));
            assertFalse(closing.isAlive(), "the close waits at most its timeout, not for room");
            assertTrue(closed.get() instanceof RawdataException && closed.get().getMessage().contains("timed out"),
                    String.valueOf(closed.get()));
            second.join(TimeUnit.SECONDS.toMillis(10));
            assertFalse(second.isAlive(), "the publish queued its window when the client closed");
        } finally {
            store.release.countDown();
        }
        List<String> left = files();
        assertTrue(left.contains("0000000000000000001.sealed.avro"), left.toString()); // for the next writer
    }

    /**
     * While a publish holds the topic's publish lock, waiting for room among the uploads, closing another producer
     * of the open client waits for the lock at most the close timeout, and says that it was the lock it waited for.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void closingAProducerBehindAPublishWaitingForRoomTimesOutOnTheLock() throws Exception {
        GatedStore store = new GatedStore();
        store.gated = true;
        AvroRawdataClient client = new AvroRawdataClient(store, new AvroUploadWindow(folder, 3600, 1, 64, 1, 1, 16, 3, 30),
                RawdataLimits.DEFAULT, 10);
        try {
            RawdataProducer producer = client.producer("t");
            RawdataProducer other = client.producer("t");
            producer.publish(message("a", 1)); // sealed; its upload waits
            assertTrue(store.uploading.await(10, TimeUnit.SECONDS));
            Thread second = new Thread(() -> producer.publish(message("b", 1))); // waits for room, holding the lock
            second.start();
            awaitWaiting(second);
            RawdataException timedOut = assertThrows(RawdataException.class, other::close);
            assertTrue(timedOut.getMessage().contains("publish lock"), timedOut.getMessage());
            store.release.countDown();
            second.join(TimeUnit.SECONDS.toMillis(10));
            assertFalse(second.isAlive(), "the publish found room once the upload went on");
        } finally {
            store.release.countDown();
            client.close();
        }
    }

    /**
     * A flush interrupted while it waits for the publish lock stops, keeps the interrupt, and says why.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aFlushInterruptedWhileWaitingForThePublishLockStops() throws Exception {
        GatedStore store = new GatedStore();
        store.gated = true;
        AvroRawdataClient client = client(store, 1, 1);
        try {
            RawdataProducer producer = client.producer("t");
            producer.publish(message("a", 1)); // sealed; its upload waits
            assertTrue(store.uploading.await(10, TimeUnit.SECONDS));
            Thread second = new Thread(() -> producer.publish(message("b", 1))); // waits for room, holding the lock
            second.start();
            awaitWaiting(second);
            AtomicReference<Throwable> flushed = new AtomicReference<>();
            AtomicReference<Boolean> interrupted = new AtomicReference<>();
            Thread flushing = new Thread(() -> {
                try {
                    client.flush("t"); // no time limit: waits for the lock
                } catch (Throwable e) { // NOSONAR: the test thread's outcome, checked below
                    flushed.set(e);
                    interrupted.set(Thread.currentThread().isInterrupted());
                }
            });
            flushing.start();
            awaitWaiting(flushing);
            flushing.interrupt();
            flushing.join(TimeUnit.SECONDS.toMillis(10));
            assertFalse(flushing.isAlive());
            assertTrue(flushed.get() instanceof RawdataException && flushed.get().getMessage().contains("Interrupted"),
                    String.valueOf(flushed.get()));
            assertEquals(Boolean.TRUE, interrupted.get(), "the interrupt is kept");
            store.release.countDown();
            second.join(TimeUnit.SECONDS.toMillis(10));
        } finally {
            store.release.countDown();
            client.close();
        }
    }

    /**
     * Closing a producer waits for the windows sealed until then, not for those that other producers of the topic
     * seal afterwards: it returns once its own window is uploaded, though a later one still waits.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void closingAProducerWaitsForItsOwnWindowsOnly() throws Exception {
        GatedStore store = new GatedStore();
        CountDownLatch first = new CountDownLatch(1);
        CountDownLatch later = new CountDownLatch(1);
        store.holds.put(0L, first);
        store.holds.put(1L, later);
        try (AvroRawdataClient client = client(store, 1 << 20, 4)) {
            RawdataProducer closingProducer = client.producer("t");
            RawdataProducer other = client.producer("t");
            closingProducer.publish(message("a", 1));
            AtomicReference<Throwable> closed = new AtomicReference<>();
            Thread closing = new Thread(() -> {
                try {
                    closingProducer.close(); // seals window 0 and waits for it
                } catch (Throwable e) { // NOSONAR: the test thread's outcome, checked below
                    closed.set(e);
                }
            });
            closing.start();
            assertTrue(store.uploading.await(10, TimeUnit.SECONDS), "window 0 is sealed and uploads");
            other.publish(message("b", 1));
            AtomicReference<Throwable> flushed = new AtomicReference<>();
            Thread flushing = new Thread(() -> {
                try {
                    client.flush("t"); // seals window 1, which waits behind window 0
                } catch (Throwable e) { // NOSONAR: the test thread's outcome, checked below
                    flushed.set(e);
                }
            });
            flushing.start();
            awaitWaiting(flushing);
            try {
                first.countDown();
                closing.join(TimeUnit.SECONDS.toMillis(10));
                assertFalse(closing.isAlive(), "returns once window 0 is uploaded, while window 1 waits");
                assertNull(closed.get());
                assertEquals(Set.of("t/0"), store.segments.keySet());
            } finally {
                later.countDown();
            }
            flushing.join(TimeUnit.SECONDS.toMillis(10));
            assertFalse(flushing.isAlive());
            assertNull(flushed.get());
            assertEquals(Set.of("t/0", "t/1"), store.segments.keySet());
        }
    }

    /**
     * Waits until the thread waits, as in a publish waiting for room or a flush waiting for uploads.
     */
    private static void awaitWaiting(Thread thread) {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.getState() != Thread.State.TIMED_WAITING && thread.getState() != Thread.State.WAITING) {
            assertTrue(System.nanoTime() < end && thread.isAlive(), "the thread waits");
            Thread.onSpinWait();
        }
    }

    /**
     * A window that a crash left open is uploaded by the next writer, which then crashes before it removes the file:
     * the writer after it finds the same bytes in the store, removes the file and goes on. It is not taken for
     * another writer.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aRecoveredWindowUploadedBeforeASecondCrashIsNotAConflict() throws Exception {
        Path topic = Files.createDirectories(folder.resolve("t"));
        RawdataMessage left = RawdataMessage.builder().id(RawdataIds.generate()).position("left").put("payload", new byte[10]).build();
        Files.write(topic.resolve("0000000000000000000.window.avro"),
                AvroSegments.encode(List.of(left), 0, RawdataIds.beginningOfTime(), 64));
        GatedStore store = new GatedStore();
        store.outcome = GatedStore.Outcome.CREATE_THEN_FAIL; // the upload is stored, then the process crashes
        try (AvroRawdataClient crashing = client(store, 1 << 20, 4)) {
            assertThrows(RawdataException.class, () -> crashing.producer("t"));
        }
        assertEquals(Set.of("t/0"), store.segments.keySet(), "uploaded before the crash");
        store.outcome = GatedStore.Outcome.CREATE;
        try (AvroRawdataClient next = client(store, 1 << 20, 4)) {
            next.producer("t").publish(message("after", 1));
            next.flush("t");
            assertEquals("after", next.lastMessage("t").position());
        }
        assertEquals(Set.of("t/0", "t/1"), store.segments.keySet());
        assertEquals(List.of(), files());
    }

    /**
     * A window uploaded before a crash, larger than a read range, is compared with the stored segment in ranges, never
     * read whole: the same bytes are its own upload and the file is removed; a byte that differs in a later range
     * sets the window aside.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aWindowUploadedBeforeACrashIsComparedInRanges() throws Exception {
        recoverAWindowUploadedBeforeACrash(true);
    }

    /**
     * As above, with a byte of the stored segment that differs in its second range: not this writer's upload, so the
     * window is set aside and the writer does not start.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aWindowThatDiffersFromTheStoredSegmentInALaterRangeIsSetAside() throws Exception {
        recoverAWindowUploadedBeforeACrash(false);
    }

    private void recoverAWindowUploadedBeforeACrash(boolean same) throws Exception {
        Path topic = Files.createDirectories(folder.resolve("t"));
        RawdataMessage left = RawdataMessage.builder().id(RawdataIds.generate()).position("left")
                .put("payload", new byte[AvroSegmentReader.STREAM_RANGE + 1000]).build();
        Files.write(topic.resolve("0000000000000000000.window.avro"),
                AvroSegments.encode(List.of(left), 0, RawdataIds.beginningOfTime(), 64));
        GatedStore store = new GatedStore();
        store.outcome = GatedStore.Outcome.CREATE_THEN_FAIL;
        try (AvroRawdataClient crashing = client(store, 1 << 30, 4)) {
            assertThrows(RawdataException.class, () -> crashing.producer("t"));
        }
        byte[] stored = store.segments.get("t/0");
        assertTrue(stored.length > AvroSegmentReader.STREAM_RANGE + 1000, "larger than a range");
        if (!same) {
            stored[stored.length - 100] ^= 1; // in the second range, within the data, not the header
        }
        store.outcome = GatedStore.Outcome.CREATE;
        store.largestRead.set(0);
        try (AvroRawdataClient next = client(store, 1 << 30, 4)) {
            if (same) {
                next.producer("t");
            } else {
                assertThrows(RawdataWriterConflictException.class, () -> next.producer("t"), "not this writer's upload");
            }
        }
        assertTrue(store.largestRead.get() <= AvroSegmentReader.STREAM_RANGE, "read in ranges: " + store.largestRead.get());
        assertEquals(same ? List.of() : List.of("0000000000000000000.sealed.avro.invalid"), files());
    }

    /**
     * An open window that does not follow the topic's end (here a gap: segment 1 of an empty topic) is set aside with
     * its own bytes, not rewritten first.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aWindowThatDoesNotFollowIsSetAsideWithItsOwnBytes() throws Exception {
        Path topic = Files.createDirectories(folder.resolve("t"));
        RawdataMessage left = RawdataMessage.builder().id(RawdataIds.generate()).position("left").build();
        byte[] window = AvroSegments.encode(List.of(left), 1, RawdataIds.beginningOfTime(), 64);
        Files.write(topic.resolve("0000000000000000001.window.avro"), window);
        GatedStore store = new GatedStore();
        try (AvroRawdataClient client = client(store, 1 << 20, 4)) {
            assertThrows(RawdataWriterConflictException.class, () -> client.producer("t"));
        }
        assertEquals(List.of("0000000000000000001.window.avro.invalid"), files());
        assertArrayEquals(window, Files.readAllBytes(topic.resolve("0000000000000000001.window.avro.invalid")));
    }

    /**
     * A crash while a recovered window was being written sealed leaves a temporary file next to the window: the next
     * writer removes it and uploads the window.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aResealCutShortIsRemovedAndTheWindowUploaded() throws Exception {
        Path topic = Files.createDirectories(folder.resolve("t"));
        RawdataMessage left = RawdataMessage.builder().id(RawdataIds.generate()).position("left").build();
        Files.write(topic.resolve("0000000000000000000.window.avro"),
                AvroSegments.encode(List.of(left), 0, RawdataIds.beginningOfTime(), 64));
        Files.write(topic.resolve("0000000000000000000.reseal.tmp"), new byte[]{'O', 'b'});
        GatedStore store = new GatedStore();
        try (AvroRawdataClient client = client(store, 1 << 20, 4)) {
            client.producer("t");
            assertEquals("left", client.lastMessage("t").position());
        }
        assertEquals(Set.of("t/0"), store.segments.keySet());
        assertEquals(List.of(), files());
    }

    /**
     * Leftovers that hold no message (a header cut short, a file without the window's header) are removed, and the
     * writer starts at the topic's end.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void leftoversWithoutMessagesAreRemoved() throws Exception {
        Path topic = Files.createDirectories(folder.resolve("t"));
        Files.write(topic.resolve("0000000000000000000.window.avro"), new byte[]{'O', 'b', 'j'});
        byte[] noHeader = AvroSegments.encode(List.of(), 1, RawdataIds.beginningOfTime(), 64);
        Files.write(topic.resolve("0000000000000000001.sealed.avro"), noHeader);
        GatedStore store = new GatedStore();
        try (AvroRawdataClient client = client(store, 1 << 20, 4)) {
            client.producer("t").publish(message("a", 1));
            client.flush("t");
        }
        assertEquals(List.of(), files());
        assertEquals(Set.of("t/0"), store.segments.keySet());
    }

    /**
     * A window that holds messages but is damaged is not understood: recovery keeps it as {@code .invalid}, never
     * deletes it. Publishes that returned are in it. A sealed window damaged in its header or its block; an open one
     * damaged in its header, which was forced to disk before its first publish (its torn tail is cut back instead).
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aDamagedLeftoverWithMessagesIsKeptAsInvalid() throws Exception {
        List<RawdataMessage> published = List.of(
                RawdataMessage.builder().id(RawdataIds.next(RawdataIds.beginningOfTime())).position("a").put("payload", new byte[100]).build());
        byte[] sealed = AvroSegments.encode(published, 0, RawdataIds.beginningOfTime(), 64);
        for (String damage : List.of("header", "block", "open window's header")) {
            Path topic = Files.createDirectories(folder.resolve("t"));
            try (Stream<Path> old = Files.list(topic)) {
                for (Path file : old.toList()) {
                    Files.delete(file);
                }
            }
            byte[] damaged = sealed.clone();
            int at = damage.equals("block") ? damaged.length - 1 : 0; // the block's sync marker, or the Avro magic
            damaged[at] ^= 0x5a;
            String name = damage.startsWith("open") ? "0000000000000000000.window.avro" : "0000000000000000000.sealed.avro";
            Files.write(topic.resolve(name), damaged);
            String after = "0000000000000000001.sealed.avro"; // a whole window after it, which can no longer follow
            Files.write(topic.resolve(after), AvroSegments.encode(List.of(RawdataMessage.builder()
                    .id(RawdataIds.next(published.get(0).id())).position("b").build()), 1, published.get(0).id(), 64));
            GatedStore store = new GatedStore();
            try (AvroRawdataClient client = client(store, 1 << 20, 4)) {
                RawdataException failure = assertThrows(RawdataException.class, () -> client.producer("t"),
                        "the writer does not start over a damaged window");
                assertTrue(String.valueOf(failure.getCause()).contains("cannot be read"), String.valueOf(failure.getCause()));
            }
            assertEquals(List.of(name + AvroTopicWriter.INVALID_SUFFIX, after + AvroTopicWriter.INVALID_SUFFIX), files(),
                    "a window damaged in its " + damage + " is set aside, and so is the window after it");
            assertEquals(Set.of(), store.segments.keySet(), "nothing uploaded");
        }
    }

    /**
     * Every call that returned is in the window file, written whole, also the calls since the file was last forced to
     * disk: what a crash of the process leaves for the next writer. Calls larger and smaller than the sync interval.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void everyReturnedCallIsInTheWindowFileWithoutASyncPerCall() throws Exception {
        GatedStore store = new GatedStore();
        try (AvroRawdataClient client = new AvroRawdataClient(store,
                new AvroUploadWindow(folder, 3600, 1L << 30, 256, 4, 30, 16, 3, 30), RawdataLimits.DEFAULT, 10)) {
            RawdataProducer producer = client.producer("t");
            List<String> published = new ArrayList<>();
            for (int call = 0; call < 7; call++) {
                List<RawdataMessage> batch = new ArrayList<>();
                int size = call % 2 == 0 ? 10 : 1; // ten messages of 100 bytes pass 256 and force; one does not
                for (int i = 0; i < size; i++) {
                    batch.add(message("c" + call + "-" + i, 100));
                    published.add("c" + call + "-" + i);
                }
                producer.publish(batch);
                assertEquals(published, leftoverPositions(), "call " + call + " is in the file when it returns");
            }
        }
    }

    /**
     * A thread with its interrupt flag set publishes, forces the file and seals windows like any other: the window
     * file is never written through an NIO channel, which an interrupted thread closes. The flag is kept, and the
     * writer goes on.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void anInterruptedPublisherWritesForcesAndSealsAndTheWriterGoesOn() throws Exception {
        GatedStore store = new GatedStore();
        try (AvroRawdataClient client = new AvroRawdataClient(store,
                new AvroUploadWindow(folder, 3600, 4000, 64, 4, 30, 16, 3, 30), RawdataLimits.DEFAULT, 10)) {
            RawdataProducer producer = client.producer("t");
            Thread.currentThread().interrupt();
            try {
                producer.publish(message("forced", 100)); // past the sync interval: the file is forced
                producer.publish(message("sealed", 5000)); // past the size: the window is sealed
                assertTrue(Thread.currentThread().isInterrupted(), "the interrupt is kept");
            } finally {
                Thread.interrupted();
            }
            producer.publish(message("after", 10));
            client.flush("t");
            assertEquals("after", client.lastMessage("t").position());
            assertEquals(Set.of("t/0", "t/1"), store.segments.keySet());
        }
    }

    private Path leaveAWindow(String position) throws IOException {
        Path topic = Files.createDirectories(folder.resolve("t"));
        RawdataMessage left = RawdataMessage.builder().id(RawdataIds.generate()).position(position).build();
        return Files.write(topic.resolve("0000000000000000000.sealed.avro"),
                AvroSegments.encode(List.of(left), 0, RawdataIds.beginningOfTime(), 64));
    }

    /**
     * While the circuit breaker is open, recovery uploads nothing: the producer fails fast, the window stays in the
     * folder, and the topic's next producer, once the breaker's pause is over, uploads it.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void recoveryWhileTheBreakerIsOpenUploadsNothingAndKeepsTheWindow() throws Exception {
        leaveAWindow("left");
        GatedStore store = new GatedStore();
        try (AvroRawdataClient client = client(store, 1 << 20, 4, 1, 1)) {
            client.breaker().failed(new IOException("test: another topic's upload failed"));
            assertEquals(AvroCircuitBreaker.State.OPEN, client.breaker().state());
            RawdataException refused = assertThrows(RawdataException.class, () -> client.producer("t"));
            assertTrue(refused.getMessage().contains("circuit breaker is open"), refused.getMessage());
            assertEquals(1, store.uploading.getCount(), "nothing was uploaded");
            assertEquals(List.of("0000000000000000000.sealed.avro"), files(), "the window waits");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            RawdataProducer producer = null;
            while (producer == null) {
                assertTrue(System.nanoTime() < deadline, "after the pause, the next producer recovers");
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(100));
                try {
                    producer = client.producer("t");
                } catch (RawdataException e) {
                    // still open
                }
            }
            assertEquals(AvroCircuitBreaker.State.CLOSED, client.breaker().state(), "the trial was recovery's upload");
            assertEquals("left", client.lastMessage("t").position());
        }
        assertEquals(List.of(), files());
    }

    /**
     * A recovery upload that fails after the store's retries counts toward the circuit breaker, as any upload does.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aFailedRecoveryUploadCountsTowardTheBreaker() throws Exception {
        leaveAWindow("left");
        GatedStore store = new GatedStore();
        store.outcome = GatedStore.Outcome.FAIL;
        try (AvroRawdataClient client = client(store, 1 << 20, 4, 1, 30)) {
            assertThrows(RawdataException.class, () -> client.producer("t"));
            assertEquals(AvroCircuitBreaker.State.OPEN, client.breaker().state());
        }
        assertEquals(List.of("0000000000000000000.sealed.avro"), files(), "the window waits for the next writer");
    }

    /**
     * A recovery upload is one of the client's uploads at once: with every place taken, it waits for one.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aRecoveryUploadWaitsForAPlaceAmongTheClientsUploads() throws Exception {
        leaveAWindow("left");
        GatedStore store = new GatedStore();
        try (AvroRawdataClient client = client(store, 1 << 20, 4)) {
            AvroUploadLimiter limiter = client.limiter();
            int places = limiter.limit();
            for (int i = 0; i < places; i++) {
                limiter.acquire();
            }
            AtomicReference<Throwable> failed = new AtomicReference<>();
            Thread recovering = new Thread(() -> {
                Thread.currentThread().interrupt(); // a thread with its flag set waits for a place like any other
                try {
                    client.producer("t");
                    assertTrue(Thread.currentThread().isInterrupted(), "the interrupt is kept");
                } catch (Throwable e) {
                    failed.set(e);
                }
            });
            recovering.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!waitsInTheLimiter(recovering)) {
                assertTrue(System.nanoTime() < deadline, "recovery waits for a place in the limiter");
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            }
            assertEquals(1, store.uploading.getCount(), "nothing was uploaded while every place was taken");
            limiter.release(false, false);
            recovering.join(TimeUnit.SECONDS.toMillis(30));
            assertFalse(recovering.isAlive());
            assertNull(failed.get(), () -> "recovery failed: " + failed.get());
            assertEquals(Set.of("t/0"), store.segments.keySet());
            for (int i = 1; i < places; i++) {
                limiter.release(false, false);
            }
        }
    }

    private static boolean waitsInTheLimiter(Thread thread) {
        return thread.getState() == Thread.State.WAITING && Arrays.stream(thread.getStackTrace()).anyMatch(frame ->
                frame.getClassName().equals(AvroUploadLimiter.class.getName()) && frame.getMethodName().startsWith("acquire"));
    }

    /**
     * A thread with its interrupt flag set gets a producer like any other: the writer takes the folder's lock and
     * uploads what a crash left. The flag is kept.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void anInterruptedThreadStartsTheWriterAndRecovers() throws Exception {
        Path topic = Files.createDirectories(folder.resolve("t"));
        RawdataMessage left = RawdataMessage.builder().id(RawdataIds.generate()).position("left").build();
        Files.write(topic.resolve("0000000000000000000.sealed.avro"),
                AvroSegments.encode(List.of(left), 0, RawdataIds.beginningOfTime(), 64));
        GatedStore store = new GatedStore();
        try (AvroRawdataClient client = client(store, 1 << 20, 4)) {
            RawdataProducer producer;
            Thread.currentThread().interrupt();
            try {
                producer = client.producer("t");
                assertTrue(Thread.currentThread().isInterrupted(), "the interrupt is kept");
            } finally {
                Thread.interrupted();
            }
            assertEquals("left", client.lastMessage("t").position(), "recovered");
            producer.publish(message("after", 1));
            client.flush("t");
            assertEquals("after", client.lastMessage("t").position());
            assertEquals(Set.of("t/0", "t/1"), store.segments.keySet());
        }
        assertEquals(List.of(), files());
    }

    /**
     * Starting a topic's writer reads the store and may upload what a crash left: a slow store there holds up only
     * that topic, never the producers of other topics, also one whose writer shares the slot of the client's map of
     * writers.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aSlowWriterStartHoldsUpOnlyItsOwnTopic() throws Exception {
        GatedStore store = new GatedStore();
        String other = sharesTheMapSlotWith("slow");
        store.slowTopic = "slow";
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try (AvroRawdataClient client = client(store, 1 << 20, 4)) {
            Future<RawdataProducer> slow = executor.submit(() -> client.producer("slow"));
            try {
                assertTrue(store.slowEntered.await(10, TimeUnit.SECONDS));
                Future<?> otherPublished = executor.submit(() -> {
                    client.producer(other).publish(message("a", 1));
                    return null;
                });
                otherPublished.get(10, TimeUnit.SECONDS); // done while the slow topic's writer starts
                assertFalse(slow.isDone());
            } finally {
                store.slowRelease.countDown(); // before the client closes, also when the test fails
            }
            slow.get(10, TimeUnit.SECONDS).publish(message("b", 1));
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * A writer that starts while the client closes is closed by its own producer call, which throws
     * RawdataClosedException: the buffer folder's lock is released, so the next client takes the topic.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aWriterStartedWhileTheClientClosesIsClosedAndReleasesItsFolder() throws Exception {
        GatedStore store = new GatedStore();
        store.slowTopic = "t";
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            AvroRawdataClient client = client(store, 1 << 20, 4);
            Future<RawdataProducer> starting = executor.submit(() -> client.producer("t"));
            assertTrue(store.slowEntered.await(10, TimeUnit.SECONDS)); // the writer is starting
            client.close(); // goes over the writers without this one
            store.slowRelease.countDown();
            ExecutionException failed = assertThrows(ExecutionException.class, () -> starting.get(10, TimeUnit.SECONDS));
            assertInstanceOf(RawdataClosedException.class, failed.getCause());
            store.slowTopic = null;
            try (AvroRawdataClient next = client(store, 1 << 20, 4); RawdataProducer producer = next.producer("t")) {
                producer.publish(message("a", 1)); // the folder's lock was released
            }
        } finally {
            store.slowRelease.countDown();
            executor.shutdownNow();
        }
    }

    /**
     * A topic that a small {@link ConcurrentHashMap} puts in the same slot as the given one.
     */
    private static String sharesTheMapSlotWith(String topic) {
        for (int i = 0; ; i++) {
            String candidate = "t" + i;
            if (slot(candidate) == slot(topic)) {
                return candidate;
            }
        }
    }

    private static int slot(String key) {
        int h = key.hashCode();
        return (h ^ (h >>> 16)) & 15; // ConcurrentHashMap's spread, in its first table of 16
    }
}

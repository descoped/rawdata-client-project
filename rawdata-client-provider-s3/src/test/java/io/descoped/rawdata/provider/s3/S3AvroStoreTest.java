package io.descoped.rawdata.provider.s3;

import io.descoped.rawdata.provider.avro.AvroChecksums;
import io.descoped.rawdata.provider.avro.AvroConfiguration;
import io.descoped.rawdata.provider.avro.AvroStore;
import io.descoped.rawdata.provider.s3.test.S3Mock;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The store's handling of S3's answers: against S3Mock, and against a transport that answers as the test says for
 * what S3Mock never does (a 409, a taken key, a lost answer).
 */
class S3AvroStoreTest {

    /**
     * A transport that answers each request as the test's function says, and records the requests.
     */
    static final class Answering extends S3Http {
        final List<Request> requests = new ArrayList<>();
        private final Answer answer;
        boolean closed;

        /**
         * How the transport answers a request.
         */
        interface Answer {
            Response apply(Request request) throws IOException;
        }

        Answering(Answer answer) {
            this.answer = answer;
        }

        @Override
        synchronized Response send(Request request) throws IOException {
            requests.add(request);
            return answer.apply(request);
        }

        synchronized long count(String method) {
            return requests.stream().filter(r -> r.method().equals(method)).count();
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static S3Http.Response answer(int status) {
        return new S3Http.Response(status, Map.of(), new byte[0]);
    }

    private static S3Http.Response answer(int status, Map<String, String> headers, byte[] body) {
        Map<String, List<String>> all = new HashMap<>();
        headers.forEach((name, value) -> all.put(name, List.of(value)));
        return new S3Http.Response(status, all, body);
    }

    private static S3Client client(S3Http http, long retryMillis) {
        return new S3Client(http, new S3Client.Bucket(URI.create("http://s3"), true, "b", "us-east-1", null, null),
                S3Credentials.ANONYMOUS, retryMillis, millis -> { }, Clock.systemUTC());
    }

    private static S3AvroStore store(S3Http http) {
        return new S3AvroStore(client(http, 1_000), "");
    }

    /**
     * A wrong bucket is an error, not an empty topic; an unreachable endpoint is an IOException after the retries.
     */
    @Test
    void failuresAreIOExceptions() {
        try (S3AvroStore store = S3Stores.mock("no-such-bucket", "")) {
            IOException read = assertThrows(IOException.class, () -> store.open("t", 0));
            assertEquals("NoSuchBucket", errorCode(read));
            IOException exists = assertThrows(IOException.class, () -> store.exists("t", 0), "a wrong bucket is not an empty topic");
            assertEquals("NoSuchBucket", errorCode(exists));
            assertTrue(exists.getMessage().contains("to check the bucket failed"), exists.getMessage());
            assertThrows(IOException.class, () -> store.create("t", 0, new byte[]{1}));
            assertThrows(IOException.class, () -> store.writeMetadata("t", "k01", new byte[]{1}));
            assertThrows(IOException.class, () -> store.metadataNames("t"));
            IOException metadata = assertThrows(IOException.class, () -> store.readMetadata("t", "k01"));
            assertEquals("NoSuchBucket", errorCode(metadata), "a wrong bucket does not read as a missing entry");
        }
        try (S3AvroStore store = new S3AvroStore(S3Stores.mockClient(S3Mock.BUCKET, Map.of("s3.endpoint", "http://127.0.0.1:1")), "")) {
            assertThrows(IOException.class, () -> store.exists("t", 0));
            assertThrows(IOException.class, () -> store.open("t", 0));
            assertThrows(IOException.class, () -> store.create("t", 0, new byte[]{1}));
            assertThrows(IOException.class, () -> store.deleteMetadata("t", "k01"));
            assertThrows(IOException.class, () -> store.readMetadata("t", "k01"));
        }
    }

    private static String errorCode(IOException e) {
        return assertInstanceOf(S3Client.S3Exception.class, e.getCause()).code();
    }

    /**
     * Server-side encryption with a KMS key id goes on the put: S3Mock checks the key id against the keys it knows,
     * and refuses this one by name.
     */
    @Test
    void aKmsKeyIsSentWithThePut() {
        String key = "arn:aws:kms:us-east-1:000000000000:key/unknown";
        try (S3AvroStore store = new S3AvroStore(S3Stores.mockClient(S3Mock.BUCKET, Map.of("s3.sse", "aws:kms",
                "s3.sse-kms-key-id", key)), "kms-" + UUID.randomUUID() + "/")) {
            IOException refused = assertThrows(IOException.class, () -> store.create("t", 0, new byte[]{1}));
            assertTrue(refused.getMessage().contains(key), refused.getMessage());
            assertTrue(store.toString().contains("kms-") && store.toString().contains("bucket=" + S3Mock.BUCKET), store.toString());
        }
    }

    /**
     * Metadata round trips, a missing entry reads empty, and a delete of anything succeeds.
     */
    @Test
    void metadataRoundTrips() throws IOException {
        try (S3AvroStore store = S3Stores.mock(S3Mock.BUCKET, "meta-" + UUID.randomUUID() + "/")) {
            store.writeMetadata("t", "k1", "v".getBytes(StandardCharsets.UTF_8));
            store.writeMetadata("t", "k2", new byte[0]);
            assertEquals(Set.of("k1", "k2"), store.metadataNames("t"));
            assertArrayEquals("v".getBytes(StandardCharsets.UTF_8), store.readMetadata("t", "k1").orElseThrow());
            assertTrue(store.readMetadata("t", "none").isEmpty());
            store.deleteMetadata("t", "k1");
            store.deleteMetadata("t", "none");
            assertEquals(Set.of("k2"), store.metadataNames("t"));
        }
    }

    /**
     * A 409 (another conditional put on the key in flight) is asked again, after a short wait, until S3 gives the
     * outcome; S3Mock never answers 409. The client is closed with the store.
     */
    @Test
    void aConflictIsAskedAgain() throws IOException {
        AtomicInteger puts = new AtomicInteger();
        Answering conflicting = new Answering(r -> puts.incrementAndGet() <= 2
                ? answer(409, Map.of(), "<Error><Code>ConditionalRequestConflict</Code></Error>".getBytes(StandardCharsets.UTF_8))
                : answer(200));
        try (S3AvroStore store = store(conflicting)) {
            assertTrue(store.create("t", 0, new byte[]{1}));
            assertEquals(3, puts.get());
        }
        assertTrue(conflicting.closed);

        Answering alwaysConflicting = new Answering(r -> answer(409));
        try (S3AvroStore store = store(alwaysConflicting)) {
            IOException failed = assertThrows(IOException.class, () -> store.create("t", 0, new byte[]{1}));
            assertTrue(failed.getMessage().startsWith("Putting t/segments/0000000000000000000.avro failed: 409"), failed.getMessage());
            assertEquals(11, alwaysConflicting.count("PUT"), "the first put and ten more");
        }
    }

    /**
     * An opened segment reads the object it was opened on ({@code If-Match} on its ETag): once the object is replaced
     * (only by hand, the engine never replaces a segment), its reads fail instead of mixing two objects.
     */
    @Test
    void anOpenedSegmentIsPinnedToItsETag() throws IOException {
        String prefix = "pinned-" + UUID.randomUUID() + "/";
        try (S3AvroStore store = S3Stores.mock(S3Mock.BUCKET, prefix);
             software.amazon.awssdk.services.s3.S3Client sdk = S3Mock.client()) {
            assertTrue(store.create("t", 0, new byte[]{1, 2, 3}));
            AvroStore.Segment opened = store.open("t", 0).orElseThrow();
            assertEquals(3, opened.size());
            assertArrayEquals(new byte[]{2, 3}, opened.read(1, 2));
            assertArrayEquals(new byte[0], opened.read(3, 2), "nothing past the end");
            sdk.putObject(put -> put.bucket(S3Mock.BUCKET).key(prefix + "t/segments/0000000000000000000.avro"),
                    RequestBody.fromBytes(new byte[]{9, 9, 9}));
            IOException changed = assertThrows(IOException.class, () -> opened.read(0, 3));
            assertTrue(changed.getMessage().contains("no longer the object that was opened"), changed.getMessage());
        }
    }

    /**
     * A read that S3 answers with fewer bytes than asked for fails.
     */
    @Test
    void aShortRangeFails() throws IOException {
        Answering http = new Answering(r -> r.method().equals("HEAD")
                ? answer(200, Map.of("Content-Length", "10", "ETag", "\"e\""), new byte[0])
                : answer(206, Map.of(), new byte[3]));
        try (S3AvroStore store = store(http)) {
            AvroStore.Segment segment = store.open("t", 0).orElseThrow();
            assertTrue(assertThrows(IOException.class, () -> segment.read(0, 5)).getMessage().contains("S3 sent 3 bytes"));
        }
    }

    /**
     * A put that finds its key taken looks at the object's size and CRC32C before it downloads anything: another
     * writer's segment costs one HEAD; a match is confirmed byte for byte.
     */
    @Test
    void aTakenKeyIsComparedByChecksumBeforeItIsDownloaded() throws IOException {
        byte[] mine = {1, 2, 3, 4};
        AtomicReference<byte[]> stored = new AtomicReference<>();
        Answering taken = new Answering(r -> switch (r.method()) {
            case "PUT" -> {
                assertEquals(AvroChecksums.crc32c(mine), r.headers().get("x-amz-checksum-crc32c"), "the put carries its CRC32C");
                yield answer(412);
            }
            case "HEAD" -> {
                assertEquals("ENABLED", r.headers().get("x-amz-checksum-mode"));
                yield answer(200, Map.of("Content-Length", String.valueOf(stored.get().length), "ETag", "\"e1\"",
                        "x-amz-checksum-crc32c", AvroChecksums.crc32c(stored.get())), new byte[0]);
            }
            default -> {
                assertEquals("bytes=0-3", r.headers().get("range"), "compared a range at a time");
                assertEquals("\"e1\"", r.headers().get("if-match"), "pinned to the object the HEAD saw");
                yield answer(206, Map.of(), stored.get());
            }
        });
        try (S3AvroStore store = store(taken)) {
            stored.set(new byte[]{9, 9, 9, 9}); // another writer's, same size
            assertFalse(store.create("t", 0, mine));
            assertEquals(0, taken.count("GET"), "told apart by its CRC32C, not downloaded");
            stored.set(mine.clone()); // our own put, its response lost
            assertTrue(store.create("t", 0, mine));
            assertEquals(1, taken.count("GET"), "a match is confirmed byte for byte");
            stored.set(new byte[]{1, 2, 3}); // another size
            assertFalse(store.create("t", 0, mine));
            assertEquals(1, taken.count("GET"));
        }
        Answering gone = new Answering(r -> answer(r.method().equals("PUT") ? 412 : 404));
        try (S3AvroStore store = store(gone)) {
            assertFalse(store.create("t", 0, mine), "taken, then gone: not ours");
        }
    }

    /**
     * A taken segment larger than one range is compared range by range, each pinned to the HEAD's ETag: a match needs
     * every range, a difference in a later range is another writer's segment, and an object that changes between
     * ranges (412 on a later range) fails the create instead of being taken for either.
     */
    @Test
    void aLargeTakenSegmentIsComparedRangeByRange() throws IOException {
        byte[] mine = new byte[S3AvroStore.COMPARE_RANGE + 100];
        new Random(7).nextBytes(mine);
        AtomicReference<byte[]> stored = new AtomicReference<>();
        AtomicInteger gets = new AtomicInteger();
        AtomicInteger changedAtGet = new AtomicInteger(-1);
        Answering taken = new Answering(r -> switch (r.method()) {
            case "PUT" -> answer(412);
            // the same size and CRC32C as ours, so only the bytes can tell them apart
            case "HEAD" -> answer(200, Map.of("Content-Length", String.valueOf(mine.length), "ETag", "\"e2\"",
                    "x-amz-checksum-crc32c", AvroChecksums.crc32c(mine)), new byte[0]);
            default -> {
                int get = gets.getAndIncrement();
                assertEquals("\"e2\"", r.headers().get("if-match"), "every range pinned to the object the HEAD saw");
                if (get == changedAtGet.get()) {
                    yield answer(412);
                }
                String[] bounds = r.headers().get("range").substring("bytes=".length()).split("-");
                int from = Integer.parseInt(bounds[0]);
                int to = Integer.parseInt(bounds[1]);
                assertTrue(to - from + 1 <= S3AvroStore.COMPARE_RANGE, "at most one range at a time: " + r.headers().get("range"));
                yield answer(206, Map.of(), Arrays.copyOfRange(stored.get(), from, to + 1));
            }
        });
        try (S3AvroStore store = store(taken)) {
            stored.set(mine.clone());
            assertTrue(store.create("t", 0, mine), "every range matches: our own segment");
            assertEquals(2, gets.get(), "two ranges");

            byte[] other = mine.clone();
            other[other.length - 1] ^= 1; // differs in the second range only
            stored.set(other);
            gets.set(0);
            assertFalse(store.create("t", 0, mine), "another writer's segment");
            assertEquals(2, gets.get());

            stored.set(mine.clone());
            gets.set(0);
            changedAtGet.set(1); // the object changes after the first range was read
            IOException changed = assertThrows(IOException.class, () -> store.create("t", 0, mine));
            assertTrue(changed.getMessage().contains("changed while it was compared"), changed.getMessage());
        }
    }

    /**
     * A range of a taken segment answered short is a failed read, never different bytes: the create fails, it does not
     * report another writer.
     */
    @Test
    void aShortRangeOfATakenSegmentFailsTheCreate() throws IOException {
        byte[] mine = new byte[100];
        new Random(7).nextBytes(mine);
        Answering taken = new Answering(r -> switch (r.method()) {
            case "PUT" -> answer(412);
            case "HEAD" -> answer(200, Map.of("Content-Length", String.valueOf(mine.length), "ETag", "\"e\"",
                    "x-amz-checksum-crc32c", AvroChecksums.crc32c(mine)), new byte[0]);
            default -> answer(206, Map.of(), Arrays.copyOf(mine, 60)); // our bytes, cut short
        });
        try (S3AvroStore store = store(taken)) {
            IOException failure = assertThrows(IOException.class, () -> store.create("t", 0, mine));
            assertTrue(failure.getMessage().contains("returned 60 of 100 bytes"), failure.getMessage());
        }
    }

    /**
     * The store passes the engine's listener to the client, which reports a segment put's throttled attempts and not
     * a metadata put's.
     */
    @Test
    void throttledSegmentPutsAreReported() throws IOException {
        AtomicInteger calls = new AtomicInteger();
        Answering http = new Answering(r -> answer(calls.incrementAndGet() % 3 == 0 ? 200 : 503));
        AtomicInteger throttled = new AtomicInteger();
        try (S3AvroStore store = new S3AvroStore(client(http, 60_000), "")) {
            store.onThrottled(throttled::incrementAndGet);
            store.writeMetadata("t", "m", new byte[]{1});
            assertEquals(0, throttled.get(), "a metadata put is not reported");
            assertTrue(store.create("t", 0, new byte[]{1}));
        }
        assertEquals(2, throttled.get(), "a segment put's two throttled attempts");
    }

    /**
     * Each call that fails after the client's retries is an IOException that names it, with the client's failure as
     * its cause: a lookup of a taken key, a range compared or read, and S3's refusal of a range.
     */
    @Test
    void eachFailedCallIsNamed() throws IOException {
        S3Http.Response head = answer(200, Map.of("Content-Length", "4", "ETag", "\"e\""), new byte[0]);
        byte[] mine = {1, 2, 3, 4};
        try (S3AvroStore store = store(new Answering(r -> {
            if (r.method().equals("PUT")) {
                return answer(412);
            }
            throw new IOException("down");
        }))) {
            IOException failed = assertThrows(IOException.class, () -> store.create("t", 0, mine));
            assertTrue(failed.getMessage().startsWith("Looking up t/segments/0000000000000000000.avro failed"), failed.getMessage());
        }
        for (int status : new int[]{403, -1}) {
            try (S3AvroStore store = store(new Answering(r -> {
                switch (r.method()) {
                    case "PUT":
                        return answer(412);
                    case "HEAD":
                        return head;
                    default:
                        if (status < 0) {
                            throw new IOException("down");
                        }
                        return answer(status);
                }
            }))) {
                IOException compared = assertThrows(IOException.class, () -> store.create("t", 0, mine));
                assertTrue(compared.getMessage().contains("bytes=0-3 of t/segments/0000000000000000000.avro"), compared.getMessage());
                AvroStore.Segment segment = store.open("t", 0).orElseThrow();
                IOException read = assertThrows(IOException.class, () -> segment.read(0, 4));
                assertTrue(read.getMessage().contains("bytes=0-3 of t/segments/0000000000000000000.avro"), read.getMessage());
            }
        }
    }

    /**
     * An interrupt ends a call as an {@link java.io.InterruptedIOException}, also while the store waits after a
     * conflict, and the thread stays interrupted.
     */
    @Test
    void anInterruptIsAnInterruptedIOException() {
        try (S3AvroStore store = store(new Answering(r -> answer(409)))) {
            Thread.currentThread().interrupt();
            try {
                assertThrows(java.io.InterruptedIOException.class, () -> store.create("t", 0, new byte[]{1}));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }
        try (S3AvroStore store = store(new Answering(r -> answer(403)))) {
            Thread.currentThread().interrupt();
            try {
                IOException failed = assertThrows(java.io.InterruptedIOException.class, () -> store.writeMetadata("t", "k", new byte[]{1}));
                assertTrue(failed.getMessage().contains("was interrupted"), failed.getMessage());
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Test
    void aSegmentsAttemptMayTakeAsLongAsItsBytesNeedAtOneMebibyteASecond() {
        assertEquals(S3AvroStore.MIN_ATTEMPT_TIMEOUT, S3AvroStore.attemptTimeout(1));
        assertEquals(S3AvroStore.MIN_ATTEMPT_TIMEOUT, S3AvroStore.attemptTimeout(60L << 20));
        assertEquals(Duration.ofSeconds(64), S3AvroStore.attemptTimeout(64L << 20), "the default window");
        assertEquals(Duration.ofSeconds(1024), S3AvroStore.attemptTimeout(1L << 30), "the largest window");
    }

    @Test
    void aRetryBudgetBelowOneSecondIsRefused() {
        Map<String, String> none = Map.of(AvroConfiguration.RETRY_MAX_SECONDS, "0");
        assertThrows(IllegalArgumentException.class, () -> AvroConfiguration.retryMaxSeconds(none));
    }
}

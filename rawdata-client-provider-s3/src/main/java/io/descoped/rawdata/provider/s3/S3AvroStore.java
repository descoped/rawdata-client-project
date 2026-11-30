package io.descoped.rawdata.provider.s3;

import io.descoped.rawdata.provider.avro.AvroChecksums;
import io.descoped.rawdata.provider.avro.AvroStore;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Topics in a bucket: {@code <prefix><topic>/segments/<number>.avro}, the number in 19 digits, and
 * {@code <prefix><topic>/metadata/<name>}, as in {@code gcs}. A segment is put in one request with
 * {@code If-None-Match: *}, so S3 creates it only if no object has its key: two writers never both create it, and
 * readers see a whole object or none.
 * <p>
 * Every put carries its CRC32C ({@code x-amz-checksum-crc32c}), so S3 refuses bytes damaged on the way. The client
 * retries a failed put. If a put succeeded but its response was lost, the retry fails its condition (412); the store
 * then compares the object's size and CRC32C with its own, and only if they match reads the object. If it holds the
 * bytes it put (an Avro file carries a random sync marker, so no other writer's file is the same) the segment counts
 * as created. When S3 answers 409 (a conditional put raced another on the same key), the store waits a little and
 * tries again, to get the outcome of the race.
 * <p>
 * A HEAD response has no body, so a missing object and a missing bucket are both a 404 to {@link #exists}. The first
 * time it sees one, the store lists the prefix once, which names a missing bucket ({@code NoSuchBucket}), so a wrong
 * bucket fails instead of looking like an empty topic.
 * <p>
 * A metadata entry is a plain put, which S3 applies atomically: the last write wins, and a retry is harmless.
 */
final class S3AvroStore implements AvroStore {

    private static final String PUTTING = "Putting ";
    private static final String GETTING = "Getting ";
    private static final String LOOKING_UP = "Looking up ";
    private static final String SEGMENT_TYPE = "avro/binary";
    private static final int MAX_CONFLICTS = 10;
    private static final long FIRST_CONFLICT_WAIT_MILLIS = 50;
    private static final long MAX_CONFLICT_WAIT_MILLIS = 1_000;

    /**
     * The shortest time an attempt of a segment upload may take before the client gives it up and retries.
     */
    static final Duration MIN_ATTEMPT_TIMEOUT = Duration.ofSeconds(60);

    /** How much of a taken segment is compared at a time. */
    static final int COMPARE_RANGE = 8 << 20;

    /**
     * The slowest upload an attempt allows for, in bytes a second: a segment's attempt may take as long as its bytes
     * need at this rate, and at least {@link #MIN_ATTEMPT_TIMEOUT}, so a large window is not given up half sent and a
     * stalled one is not waited for without end.
     */
    static final long MIN_UPLOAD_BYTES_PER_SECOND = 1L << 20;

    private final S3Client s3;
    private final String prefix;
    private volatile boolean bucketSeen;

    /**
     * Creates a store.
     *
     * @param s3     the bucket's client; closed with the store
     * @param prefix the folder of the topics in the bucket, empty or ending in {@code /}
     */
    S3AvroStore(S3Client s3, String prefix) {
        this.s3 = s3;
        this.prefix = prefix;
    }

    /**
     * How long an attempt of a segment upload of this size may take.
     *
     * @param bytes the segment's size
     * @return the timeout
     */
    static Duration attemptTimeout(long bytes) {
        Duration needed = Duration.ofSeconds((bytes + MIN_UPLOAD_BYTES_PER_SECOND - 1) / MIN_UPLOAD_BYTES_PER_SECOND);
        return needed.compareTo(MIN_ATTEMPT_TIMEOUT) > 0 ? needed : MIN_ATTEMPT_TIMEOUT;
    }

    @Override
    public boolean create(String topic, long segment, byte[] content) throws IOException {
        String key = segment(topic, segment);
        for (int conflicts = 0; ; conflicts++) {
            boolean created;
            try {
                // the engine's own array, sent and never copied: the engine reads each window into a new array and never
                // changes it during its upload; S3 refuses the put if the bytes it got differ from the checksum
                created = s3.createIfAbsent(key, SEGMENT_TYPE, content, attemptTimeout(content.length));
            } catch (S3Client.S3Exception e) {
                if (e.status() != S3Client.CONFLICT || conflicts == MAX_CONFLICTS) {
                    throw failed(PUTTING + key, e);
                }
                waitAfterConflict(conflicts); // another conditional put on the key was in flight; ask again for the outcome
                continue;
            } catch (IOException e) {
                throw failed(PUTTING + key, e);
            }
            return created || holds(key, content); // taken: our own put, if a retry found it
        }
    }

    /**
     * Whether a taken key holds these bytes: its size and CRC32C first, so another writer's segment is told apart
     * without downloading it; only when they match are the bytes compared.
     */
    private boolean holds(String key, byte[] content) throws IOException {
        Optional<S3Client.Head> found;
        try {
            found = s3.head(key, true);
        } catch (IOException e) {
            throw failed(LOOKING_UP + key, e);
        }
        if (found.isEmpty()) {
            return false;
        }
        S3Client.Head head = found.get();
        if (head.size() != content.length
                || head.crc32c() != null && !head.crc32c().equals(AvroChecksums.crc32c(content))) {
            return false;
        }
        return sameBytes(key, head.eTag(), content);
    }

    /**
     * Compares the object with the bytes a range at a time, pinned to the object the HEAD saw, so a taken segment is
     * never held whole in memory next to the window.
     */
    private boolean sameBytes(String key, String eTag, byte[] content) throws IOException {
        for (int offset = 0; offset < content.length; offset += COMPARE_RANGE) {
            int length = Math.min(COMPARE_RANGE, content.length - offset);
            String range = "bytes=" + offset + "-" + (offset + length - 1);
            byte[] stored;
            try {
                stored = s3.get(key, range, eTag);
            } catch (S3Client.S3Exception e) {
                if (e.status() == S3Client.PRECONDITION_FAILED || e.status() == S3Client.NOT_FOUND) {
                    throw new IOException("Segment " + key + " changed while it was compared (ETag " + eTag + ")", e);
                }
                throw failed(GETTING + range + " of " + key, e);
            } catch (IOException e) {
                throw failed(GETTING + range + " of " + key, e);
            }
            if (stored.length != length) { // a short answer is a failed read, never different bytes (a writer conflict)
                throw new IOException(GETTING + range + " of " + key + " returned " + stored.length + " of " + length
                        + " bytes");
            }
            if (!Arrays.equals(content, offset, offset + length, stored, 0, length)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void onThrottled(Runnable listener) {
        s3.onThrottled(listener);
    }

    private static void waitAfterConflict(int conflicts) throws InterruptedIOException {
        long ceiling = Math.min(MAX_CONFLICT_WAIT_MILLIS, FIRST_CONFLICT_WAIT_MILLIS << conflicts);
        try {
            TimeUnit.MILLISECONDS.sleep(ThreadLocalRandom.current().nextLong(ceiling / 2, ceiling + 1));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            InterruptedIOException interrupted = new InterruptedIOException("Interrupted while putting to S3");
            interrupted.initCause(e);
            throw interrupted;
        }
    }

    /**
     * Opens a segment, pinned to its ETag: every range is read with {@code If-Match} on it.
     */
    @Override
    public Optional<Segment> open(String topic, long segment) throws IOException {
        String key = segment(topic, segment);
        Optional<S3Client.Head> found = head(key);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        long size = found.get().size();
        String eTag = found.get().eTag();
        return Optional.of(new Segment() {
            @Override
            public long size() {
                return size;
            }

            @Override
            public byte[] read(long offset, int length) throws IOException {
                int available = (int) Math.max(0, Math.min(length, size - offset));
                if (available == 0) {
                    return new byte[0];
                }
                String range = "bytes=" + offset + "-" + (offset + available - 1);
                byte[] bytes;
                try {
                    bytes = s3.get(key, range, eTag);
                } catch (S3Client.S3Exception e) {
                    if (e.status() == S3Client.PRECONDITION_FAILED || e.status() == S3Client.NOT_FOUND) {
                        throw new IOException("Segment " + key + " is no longer the object that was opened (ETag " + eTag + ")", e);
                    }
                    throw failed(GETTING + range + " of " + key, e);
                } catch (IOException e) {
                    throw failed(GETTING + range + " of " + key, e);
                }
                if (bytes.length != available) {
                    throw new IOException("S3 sent " + bytes.length + " bytes of " + key + " for " + range);
                }
                return bytes;
            }
        });
    }

    @Override
    public boolean exists(String topic, long segment) throws IOException {
        return head(segment(topic, segment)).isPresent();
    }

    private Optional<S3Client.Head> head(String key) throws IOException {
        Optional<S3Client.Head> found;
        try {
            found = s3.head(key, false);
        } catch (IOException e) {
            throw failed(LOOKING_UP + key, e);
        }
        if (found.isPresent()) {
            bucketSeen = true;
        } else {
            checkBucket();
        }
        return found;
    }

    /**
     * Fails if the bucket does not exist; asks S3 only until the bucket has been seen once.
     */
    private void checkBucket() throws IOException {
        if (!bucketSeen) {
            String what = "Listing " + prefix + " to check the bucket";
            try {
                s3.list(prefix, null, 1);
            } catch (S3Client.S3Exception e) {
                throw new IOException(what + " failed: " + e.getMessage(), e);
            } catch (IOException e) {
                throw failed(what, e);
            }
            bucketSeen = true;
        }
    }

    @Override
    public Set<String> metadataNames(String topic) throws IOException {
        String folder = prefix + topic + "/metadata/";
        Set<String> names = new TreeSet<>();
        try {
            for (String key : s3.list(folder, "/", 0)) {
                names.add(key.substring(folder.length()));
            }
        } catch (IOException e) {
            throw failed("Listing " + folder, e);
        }
        return names;
    }

    @Override
    public Optional<byte[]> readMetadata(String topic, String name) throws IOException {
        String key = metadata(topic, name);
        try {
            return Optional.of(s3.get(key, null, null));
        } catch (S3Client.S3Exception e) {
            if ("NoSuchKey".equals(e.code())) {
                return Optional.empty(); // not NoSuchBucket, also a 404: a wrong bucket fails instead of reading empty
            }
            throw failed(GETTING + key, e);
        } catch (IOException e) {
            throw failed(GETTING + key, e);
        }
    }

    @Override
    public void writeMetadata(String topic, String name, byte[] value) throws IOException {
        String key = metadata(topic, name);
        try {
            s3.put(key, "application/octet-stream", value);
        } catch (IOException e) {
            throw failed(PUTTING + key, e);
        }
    }

    @Override
    public void deleteMetadata(String topic, String name) throws IOException {
        String key = metadata(topic, name);
        try {
            s3.delete(key);
        } catch (IOException e) {
            throw failed("Deleting " + key, e);
        }
    }

    @Override
    public void close() {
        s3.close();
    }

    /**
     * A call that failed, as an {@link IOException} naming it, with the client's failure as its cause; an
     * interrupt as an {@link InterruptedIOException}, as the engine's other stores give it, and one the client
     * already gave as such unchanged.
     */
    private static IOException failed(String what, IOException e) {
        if (e instanceof InterruptedIOException) {
            return e;
        }
        if (Thread.currentThread().isInterrupted()) {
            InterruptedIOException interrupted = new InterruptedIOException(what + " was interrupted");
            interrupted.initCause(e);
            return interrupted;
        }
        // the client's own failures already name the call, S3's code and request id
        return new IOException(e instanceof S3Client.S3Exception ? e.getMessage() : what + " failed: " + e.getMessage(), e);
    }

    private String segment(String topic, long segment) {
        return prefix + topic + "/segments/" + String.format("%019d.avro", segment);
    }

    private String metadata(String topic, String name) {
        return prefix + topic + "/metadata/" + name; // fits in 1024 bytes: the API's key limit and the prefix limit
    }

    @Override
    public String toString() {
        return "S3AvroStore{bucket=" + s3.bucket() + ", prefix=" + prefix + '}';
    }
}

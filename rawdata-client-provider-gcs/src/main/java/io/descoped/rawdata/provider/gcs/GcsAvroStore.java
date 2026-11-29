package io.descoped.rawdata.provider.gcs;

import io.descoped.rawdata.provider.avro.AvroChecksums;
import io.descoped.rawdata.provider.avro.AvroStore;

import java.io.IOException;
import java.util.Arrays;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;

/**
 * Topics in a bucket: {@code <prefix><topic>/segments/<number>.avro}, the number in 19 digits, and
 * {@code <prefix><topic>/metadata/<name>}. A segment is uploaded in one request with the precondition that no object
 * has its name ({@code ifGenerationMatch=0}), so two writers never both create it, and readers see a whole object or
 * none.
 * <p>
 * Every upload carries its CRC32C ({@code X-Goog-Hash}), so GCS refuses bytes damaged on the way. The client retries
 * a failed upload. If an upload succeeded but its response was lost, the retry fails its precondition; the store then
 * compares the object's size and CRC32C with its own, and only if they match reads that generation, in ranges. If it holds the bytes
 * it uploaded (an Avro file carries a random sync marker, so no other writer's file is the same) the segment counts
 * as created. Another writer's segment is so told apart without downloading it.
 * <p>
 * A metadata entry is written with a precondition on the generation it replaces (or that there is none), so the client
 * may retry the upload, for example when GCS limits writes to one object name to about one per second. When another
 * writer changed the entry meanwhile, the write starts over, so the last write wins; after 10 rounds that each lost, it
 * gives up with an {@link IOException} naming the object.
 * <p>
 * GCS answers 404 for a missing object and for a missing bucket. The first time the store gets one, on a read or a
 * delete, it lists the bucket once, so a wrong bucket fails instead of looking like an empty topic or a removal that
 * succeeded.
 */
final class GcsAvroStore implements AvroStore {

    /**
     * How much of a segment {@link #open} reads: its header, which is a few hundred bytes of schema and the
     * summary, with room to spare. The same as the engine's first header range ({@code AvroSegmentReader.HEADER_RANGE},
     * not visible here), so a seek's header read is the open itself; change both together. A read that starts within
     * it takes those bytes and downloads only the rest, so nothing is downloaded twice.
     */
    static final int START = 8 * 1024;

    /**
     * The range a taken segment is compared in.
     */
    private static final int COMPARE_RANGE = 8 * 1024 * 1024;

    /**
     * How many times a metadata write is tried while the entry keeps changing under it.
     */
    private static final int METADATA_ROUNDS = 10;

    private final GcsClient client;
    private final String bucket;
    private final String prefix;
    private volatile boolean bucketSeen;

    GcsAvroStore(GcsClient client, String bucket, String prefix) {
        this.client = client;
        this.bucket = bucket;
        this.prefix = prefix;
    }

    @Override
    public boolean create(String topic, long segment, byte[] content) throws IOException {
        String name = segment(topic, segment);
        if (client.upload(bucket, name, "avro/binary", content, 0, true)) {
            return true;
        }
        // Taken: by another writer, or by our own upload whose response was lost. The size and CRC32C tell another
        // writer's segment apart without downloading it; only when they match are the bytes compared.
        Optional<GcsClient.ObjectInfo> stored = client.info(bucket, name);
        if (stored.isEmpty() || stored.get().size() != content.length
                || stored.get().crc32c() != null && !stored.get().crc32c().equals(AvroChecksums.crc32c(content))) {
            return false;
        }
        return sameBytes(name, stored.get().generation(), content);
    }

    /**
     * Whether a stored generation holds these bytes, compared a range at a time, never read whole into memory.
     */
    private boolean sameBytes(String name, long generation, byte[] content) throws IOException {
        for (int offset = 0; offset < content.length; offset += COMPARE_RANGE) {
            int length = Math.min(COMPARE_RANGE, content.length - offset);
            byte[] stored = client.downloadRange(bucket, name, generation, offset, length);
            if (!Arrays.equals(content, offset, offset + length, stored, 0, length)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void onThrottled(Runnable listener) {
        client.onThrottled(listener);
    }

    /**
     * Opens a segment by reading its first {@link #START} bytes, which name its generation and size, and pins it to
     * that generation: every later range is read from it ({@code generation=}). A read within those bytes costs no
     * request, so a reader that needs only the header makes one request, not two. The bytes are all it keeps.
     */
    @Override
    public Optional<Segment> open(String topic, long segment) throws IOException {
        String name = segment(topic, segment);
        Optional<GcsClient.ObjectStart> found = client.downloadStart(bucket, name, START);
        if (found.isEmpty()) {
            checkBucket(); // a 404 is a missing object or a missing bucket
            return Optional.empty();
        }
        bucketSeen = true;
        GcsClient.ObjectStart opened = found.get();
        byte[] start = opened.start();
        return Optional.of(new Segment() {
            @Override
            public long size() {
                return opened.size();
            }

            @Override
            public byte[] read(long offset, int length) throws IOException {
                int available = (int) Math.max(0, Math.min(length, opened.size() - offset));
                if (available == 0) {
                    return new byte[0];
                }
                if (offset + available <= start.length) {
                    return Arrays.copyOfRange(start, (int) offset, (int) offset + available);
                }
                if (offset >= start.length) {
                    return client.downloadRange(bucket, name, opened.generation(), offset, available);
                }
                // the start that open read, then the rest from the same generation
                int kept = start.length - (int) offset;
                byte[] rest = client.downloadRange(bucket, name, opened.generation(), start.length,
                        available - kept);
                byte[] range = Arrays.copyOfRange(start, (int) offset, (int) offset + available);
                System.arraycopy(rest, 0, range, kept, rest.length);
                return range;
            }
        });
    }

    /**
     * Fails if the bucket does not exist; asks GCS only until the bucket has been seen once.
     */
    private void checkBucket() throws IOException {
        if (!bucketSeen) {
            client.checkBucket(bucket, prefix);
            bucketSeen = true;
        }
    }

    private Optional<byte[]> absentIfTheBucketExists(Optional<byte[]> content) throws IOException {
        if (content.isPresent()) {
            bucketSeen = true;
        } else {
            checkBucket(); // a 404 is a missing object or a missing bucket
        }
        return content;
    }

    @Override
    public boolean exists(String topic, long segment) throws IOException {
        if (client.generation(bucket, segment(topic, segment)).isPresent()) {
            bucketSeen = true;
            return true;
        }
        checkBucket();
        return false;
    }

    @Override
    public Set<String> metadataNames(String topic) throws IOException {
        String folder = prefix + topic + "/metadata/";
        Set<String> names = new TreeSet<>();
        for (String name : client.list(bucket, folder)) {
            names.add(name.substring(folder.length()));
        }
        return names;
    }

    @Override
    public Optional<byte[]> readMetadata(String topic, String name) throws IOException {
        return absentIfTheBucketExists(client.download(bucket, metadata(topic, name)));
    }

    @Override
    public void writeMetadata(String topic, String name, byte[] value) throws IOException {
        String object = metadata(topic, name);
        for (int round = 0; round < METADATA_ROUNDS; round++) {
            OptionalLong current = client.generation(bucket, object);
            if (client.upload(bucket, object, "application/octet-stream", value, current.orElse(0), false)) {
                return;
            }
            // another writer changed the entry meanwhile; write again over its value
        }
        throw new IOException("Writing " + object + " failed: it changed under every one of " + METADATA_ROUNDS
                + " writes");
    }

    @Override
    public void deleteMetadata(String topic, String name) throws IOException {
        if (!client.delete(bucket, metadata(topic, name))) {
            checkBucket(); // a 404 is a missing object or a missing bucket
        }
    }

    @Override
    public void close() {
        client.close();
    }

    private String segment(String topic, long segment) {
        return prefix + topic + "/segments/" + String.format("%019d.avro", segment);
    }

    private String metadata(String topic, String name) {
        return prefix + topic + "/metadata/" + name; // fits in 1024 bytes: the API's key limit and the prefix limit
    }

    @Override
    public String toString() {
        return "GcsAvroStore{bucket=" + bucket + ", prefix=" + prefix + '}';
    }
}

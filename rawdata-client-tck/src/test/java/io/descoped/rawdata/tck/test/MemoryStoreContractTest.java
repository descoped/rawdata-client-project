package io.descoped.rawdata.tck.test;

import io.descoped.rawdata.provider.avro.AvroStore;
import io.descoped.rawdata.tck.avro.AvroStoreContractTest;
import org.junit.jupiter.api.Test;
import org.opentest4j.AssertionFailedError;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The store contract against the smallest store that keeps it: maps in memory. It checks the TCK itself, as
 * {@link MemoryContractTest} does for the client contract.
 */
class MemoryStoreContractTest extends AvroStoreContractTest {

    // one location per test, which every store of the test shares, as the stores of a bucket do
    private final Map<String, byte[]> segments = new ConcurrentHashMap<>();
    private final Map<String, Map<String, byte[]>> metadata = new ConcurrentHashMap<>();

    @Override
    protected AvroStore createStore() {
        return new MemoryStore(false, false, segments, metadata);
    }

    @Override
    protected AvroStore createMissingStore() {
        return new MemoryStore(true, false, new ConcurrentHashMap<>(), new ConcurrentHashMap<>());
    }

    /**
     * The race test fails a store that checks whether a segment exists and then writes it: it checks the TCK.
     */
    @Test
    void theRaceTestFailsAStoreThatChecksAndThenWrites() throws Exception {
        MemoryStoreContractTest broken = new MemoryStoreContractTest() {
            @Override
            protected AvroStore createStore() {
                return new MemoryStore(false, true, segments(), metadata());
            }
        };
        broken.createTheStore();
        try {
            assertThrows(AssertionFailedError.class, broken::writersRacingForASegmentCreateItOnce);
        } finally {
            broken.closeTheStore();
        }
    }

    Map<String, byte[]> segments() {
        return segments;
    }

    Map<String, Map<String, byte[]>> metadata() {
        return metadata;
    }

    static final class MemoryStore implements AvroStore {

        private final boolean missing;
        private final boolean checkThenWrite;
        private final Map<String, byte[]> segments;
        private final Map<String, Map<String, byte[]>> metadata;

        MemoryStore(boolean missing, boolean checkThenWrite, Map<String, byte[]> segments, Map<String, Map<String, byte[]>> metadata) {
            this.missing = missing;
            this.checkThenWrite = checkThenWrite;
            this.segments = segments;
            this.metadata = metadata;
        }

        private void check() throws IOException {
            if (missing) {
                throw new IOException("No such store");
            }
        }

        private static String key(String topic, long segment) {
            return topic + "/" + segment;
        }

        @Override
        public boolean create(String topic, long segment, byte[] content) throws IOException {
            check();
            if (checkThenWrite) { // the mistake the race test catches
                byte[] found = segments.get(key(topic, segment));
                if (found != null) {
                    return Arrays.equals(found, content);
                }
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException();
                }
                segments.put(key(topic, segment), content.clone());
                return true;
            }
            byte[] stored = segments.putIfAbsent(key(topic, segment), content.clone());
            return stored == null || Arrays.equals(stored, content);
        }

        @Override
        public Optional<Segment> open(String topic, long segment) throws IOException {
            check();
            byte[] content = segments.get(key(topic, segment));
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
                    return Arrays.copyOfRange(content, (int) offset, (int) Math.min(content.length, offset + length));
                }
            });
        }

        @Override
        public boolean exists(String topic, long segment) throws IOException {
            check();
            return segments.containsKey(key(topic, segment));
        }

        @Override
        public Set<String> metadataNames(String topic) throws IOException {
            check();
            return new TreeSet<>(metadata.getOrDefault(topic, Map.of()).keySet());
        }

        @Override
        public Optional<byte[]> readMetadata(String topic, String name) throws IOException {
            check();
            return Optional.ofNullable(metadata.getOrDefault(topic, Map.of()).get(name)).map(byte[]::clone);
        }

        @Override
        public void writeMetadata(String topic, String name, byte[] value) throws IOException {
            check();
            metadata.computeIfAbsent(topic, t -> new ConcurrentHashMap<>()).put(name, value.clone());
        }

        @Override
        public void deleteMetadata(String topic, String name) throws IOException {
            check();
            Map<String, byte[]> entries = metadata.get(topic);
            if (entries != null) {
                entries.remove(name);
            }
        }

        @Override
        public void close() {
            // nothing to release
        }
    }
}

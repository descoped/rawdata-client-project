package io.descoped.rawdata.bridge;

import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.tck.avro.AvroClientContractTest;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

/**
 * The contract tests of the Avro providers, unchanged, through bridge processes running the {@code filesystem}
 * provider: each client is a process of its own, as each bridge is.
 */
class BridgeFilesystemContractTest extends AvroClientContractTest {

    @TempDir
    static Path folder;

    @Override
    protected Map<String, String> configuration() {
        return Bridges.through(Map.of(
                RawdataClient.PROVIDER_KEY, "filesystem",
                "filesystem.storage-folder", folder.resolve("topics").toString(),
                "local-temp-folder", folder.resolve("buffer-" + UUID.randomUUID()).toString(),
                "avro-file.max.seconds", "1",
                "avro-file.sync.interval", "200",
                "listing.min-interval-seconds", "0"));
    }

    /**
     * A missing folder is created, so the store that cannot exist is a folder inside a regular file.
     */
    @Override
    protected Map<String, String> missingStoreConfiguration() {
        try {
            Path file = folder.resolve("a-file");
            if (!Files.exists(file)) {
                Files.createFile(file);
            }
            return Bridges.through(Map.of(
                    RawdataClient.PROVIDER_KEY, "filesystem",
                    "filesystem.storage-folder", file.resolve("topics").toString(),
                    "local-temp-folder", folder.resolve("buffer").toString()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * The bridge's flush, as a host flushes a topic.
     */
    @Override
    protected void awaitPublished(RawdataClient client, String topic) {
        ((BridgeRawdataClient) client).flush(topic);
    }
}

package io.descoped.rawdata.copy;

import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.api.RawdataConsumer;
import io.descoped.rawdata.api.RawdataIds;
import io.descoped.rawdata.api.RawdataMessage;
import io.descoped.rawdata.api.RawdataProducer;
import io.descoped.rawdata.api.spi.RawdataLimits;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.bridge.SLF4JBridgeHandler;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(120)
class RawdataCopyToolTest {

    @TempDir
    Path folder;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private Map<String, String> filesystem(String name) {
        return Map.of(
                RawdataClient.PROVIDER_KEY, "filesystem",
                "filesystem.storage-folder", folder.resolve(name).toString(),
                "local-temp-folder", folder.resolve(name + "-buffer").toString(),
                "avro-file.max.seconds", "1",
                "listing.min-interval-seconds", "0");
    }

    private Path config(Map<String, String> source, Map<String, String> target) throws IOException {
        Map<String, String> all = new LinkedHashMap<>();
        source.forEach((key, value) -> all.put("source." + key, value));
        target.forEach((key, value) -> all.put("target." + key, value));
        Path file = folder.resolve("copy-" + UUID.randomUUID() + ".properties");
        Files.writeString(file, all.entrySet().stream()
                .map(entry -> entry.getKey() + "=" + entry.getValue().replace("\\", "\\\\"))
                .collect(Collectors.joining("\n")));
        return file;
    }

    private int run(String... args) {
        out.reset();
        err.reset();
        return RawdataCopyTool.run(args, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    private String out() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return err.toString(StandardCharsets.UTF_8);
    }

    private static void publish(Map<String, String> configuration, String topic, int from, int to) {
        try (RawdataClient client = RawdataClient.create(configuration); RawdataProducer producer = client.producer(topic)) {
            for (int i = from; i < to; i++) {
                producer.publish(RawdataMessage.builder().position("m" + i).orderingGroup("g").sequenceNumber(i)
                        .put("payload", ("value " + i).getBytes(StandardCharsets.UTF_8)).build());
            }
        }
    }

    private static List<RawdataMessage> read(Map<String, String> configuration, String topic) throws InterruptedException {
        try (RawdataClient client = RawdataClient.create(configuration); RawdataConsumer consumer = client.consumer(topic)) {
            List<RawdataMessage> read = new ArrayList<>();
            List<RawdataMessage> batch;
            while (!(batch = consumer.receiveUpTo(1000, Duration.ofMillis(300))).isEmpty()) {
                read.addAll(batch);
            }
            return read;
        }
    }

    @Test
    void copiesTopicsKeepingIdsAndOrder() throws Exception {
        Map<String, String> source = filesystem("source");
        Map<String, String> target = filesystem("target");
        publish(source, "a", 0, 25);
        publish(source, "b", 0, 3);
        Path config = config(source, target);
        assertEquals(RawdataCopyTool.OK, run("--config", config.toString(), "--batch-size", "7", "--idle-timeout-ms", "200", "a", "b:renamed"), err());
        assertEquals("a -> a: 25 messages\nb -> renamed: 3 messages\n", out().replace(System.lineSeparator(), "\n"));
        assertEquals(read(source, "a"), read(target, "a"));
        assertEquals(read(source, "b"), read(target, "renamed"));
    }

    /**
     * The tool takes the target's limits from {@code target.*}: messages that together exceed the target's publish
     * limit are copied in calls that fit it.
     */
    @Test
    void publishesInCallsThatFitTheTargetsPublishLimit() throws Exception {
        Map<String, String> source = filesystem("source");
        Map<String, String> target = new HashMap<>(filesystem("target"));
        target.put(RawdataLimits.MAX_POSITION_BYTES, "100");
        target.put(RawdataLimits.MAX_PUBLISH_BYTES, "1000");
        try (RawdataClient client = RawdataClient.create(source); RawdataProducer producer = client.producer("a")) {
            for (int i = 0; i < 10; i++) {
                producer.publish(RawdataMessage.builder().position("m" + i).put("v", new byte[300]).build());
            }
        }
        Path config = config(source, target);
        assertEquals(RawdataCopyTool.OK, run("--config", config.toString(), "--idle-timeout-ms", "200", "a"), err());
        assertEquals(read(source, "a"), read(target, "a"));
    }

    /**
     * A second run continues after the target's last id and copies only what is new.
     */
    @Test
    void aSecondRunContinuesWhereTheFirstStopped() throws Exception {
        Map<String, String> source = filesystem("source");
        Map<String, String> target = filesystem("target");
        Path config = config(source, target);
        publish(source, "a", 0, 10);
        assertEquals(RawdataCopyTool.OK, run("--config", config.toString(), "--idle-timeout-ms", "200", "a"), err());
        UUID last = read(target, "a").get(9).id();
        publish(source, "a", 10, 15);
        assertEquals(RawdataCopyTool.OK, run("--config", config.toString(), "--idle-timeout-ms", "200", "a"), err());
        assertEquals("a -> a: 5 messages after " + last + "\n", out().replace(System.lineSeparator(), "\n"));
        assertEquals(RawdataCopyTool.OK, run("--config", config.toString(), "--idle-timeout-ms", "200", "a"), err());
        assertTrue(out().startsWith("a -> a: 0 messages after"), out());
        assertEquals(read(source, "a"), read(target, "a"));
    }

    @Test
    void metadataIsCopiedWhenAsked() throws Exception {
        Map<String, String> source = filesystem("source");
        Map<String, String> target = filesystem("target");
        try (RawdataClient client = RawdataClient.create(source)) {
            client.metadata("a").put("checkpoint", new byte[]{1, 2}).put("owner", new byte[]{3});
        }
        Path config = config(source, target);
        assertEquals(RawdataCopyTool.OK, run("--config", config.toString(), "--idle-timeout-ms", "100", "a"), err());
        try (RawdataClient client = RawdataClient.create(target)) {
            assertEquals(Set.of(), client.metadata("a").keys());
        }
        assertEquals(RawdataCopyTool.OK, run("--config", config.toString(), "--idle-timeout-ms", "100", "--metadata", "a"), err());
        assertEquals("a -> a: 0 messages, 2 metadata entries\n", out().replace(System.lineSeparator(), "\n"));
        try (RawdataClient client = RawdataClient.create(target)) {
            assertArrayEquals(new byte[]{1, 2}, client.metadata("a").get("checkpoint"));
            assertArrayEquals(new byte[]{3}, client.metadata("a").get("owner"));
        }
    }

    @Test
    void aCopyCanStartAtAnIdOrATime() throws Exception {
        Map<String, String> source = filesystem("source");
        long base = System.currentTimeMillis() - 100_000;
        try (RawdataClient client = RawdataClient.create(source); RawdataProducer producer = client.producer("a")) {
            for (int i = 0; i < 10; i++) {
                producer.publish(RawdataMessage.builder().id(RawdataIds.beginningOf(base + 1000L * i)).position("m" + i).build());
            }
        }
        Path byId = config(source, filesystem("by-id"));
        assertEquals(RawdataCopyTool.OK, run("--config", byId.toString(), "--idle-timeout-ms", "100",
                "--from-id", RawdataIds.beginningOf(base + 7000).toString(), "a"), err());
        assertEquals(List.of("m7", "m8", "m9"), read(filesystem("by-id"), "a").stream().map(RawdataMessage::position).toList());

        Path byTime = config(source, filesystem("by-time"));
        assertEquals(RawdataCopyTool.OK, run("--config", byTime.toString(), "--idle-timeout-ms", "100",
                "--from-time", Instant.ofEpochMilli(base + 8500).toString(), "a"), err());
        assertEquals(List.of("m9"), read(filesystem("by-time"), "a").stream().map(RawdataMessage::position).toList());

        Path byMillis = config(source, filesystem("by-millis"));
        assertEquals(RawdataCopyTool.OK, run("--config", byMillis.toString(), "--idle-timeout-ms", "100",
                "--from-time", String.valueOf(base + 8000), "a"), err());
        assertEquals(List.of("m8", "m9"), read(filesystem("by-millis"), "a").stream().map(RawdataMessage::position).toList());
    }

    /**
     * A move from the filesystem provider to PostgreSQL 18 keeps every field.
     */
    @Test
    void copiesFromFilesystemToPostgres() throws Exception {
        try (PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18-alpine")) {
            postgres.start();
            Map<String, String> target = Map.of(
                    RawdataClient.PROVIDER_KEY, "postgres",
                    "postgres.driver.host", postgres.getHost(),
                    "postgres.driver.port", String.valueOf(postgres.getFirstMappedPort()),
                    "postgres.driver.user", postgres.getUsername(),
                    "postgres.driver.password", postgres.getPassword(),
                    "postgres.driver.database", postgres.getDatabaseName(),
                    "rawdata.postgres.consumer.prefetch-poll-interval-when-empty", "50");
            Map<String, String> source = filesystem("source");
            publish(source, "a", 0, 50);
            Path config = config(source, target);
            assertEquals(RawdataCopyTool.OK, run("--config", config.toString(), "--batch-size", "20", "--idle-timeout-ms", "200", "a"), err());
            assertEquals(read(source, "a"), read(target, "a"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "--config", "--unknown x", "a", "--config missing.properties a", "--config CONFIG",
            "--config CONFIG --from-id 00000000-0000-4000-8000-000000000000 a",
            "--config CONFIG --from-time yesterday a", "--config CONFIG --from-time 1 --from-id ID a",
            "--config CONFIG --from-time 999999999999999999 a", "--config CONFIG --from-time 1969-12-31T23:59:59Z a",
            "--config CONFIG a/b", "--config CONFIG --batch-size 0 a", "--config CONFIG --idle-timeout-ms x a",
            "--config --metadata a"})
    void wrongArgumentsAreReported(String line) throws Exception {
        Path config = config(filesystem("source"), filesystem("target"));
        String[] args = line.isEmpty() ? new String[0] : line.replace("CONFIG", config.toString())
                .replace("ID", RawdataIds.generate().toString()).split(" ");
        assertEquals(RawdataCopyTool.USAGE, run(args), out());
        assertTrue(err().contains("Usage: rawdata-copy"), err());
    }

    @Test
    void aConfigurationWithoutTargetIsReported() throws Exception {
        Path config = config(filesystem("source"), Map.of());
        assertEquals(RawdataCopyTool.USAGE, run("--config", config.toString(), "a"));
        assertTrue(err().contains("target.rawdata.client.provider"), err());
    }

    /**
     * A provider that does not exist or refuses its configuration is a usage error: nothing is copied.
     */
    @Test
    void aRefusedProviderConfigurationIsAUsageError() throws Exception {
        Path unknown = config(Map.of(RawdataClient.PROVIDER_KEY, "no-such-provider"), filesystem("target"));
        assertEquals(RawdataCopyTool.USAGE, run("--config", unknown.toString(), "a"));
        assertTrue(err().contains("The source configuration is refused"), err());
        assertFalse(err().contains("Usage: rawdata-copy"), "the arguments were right: " + err());
        Path incomplete = config(filesystem("source"), Map.of(RawdataClient.PROVIDER_KEY, "postgres"));
        assertEquals(RawdataCopyTool.USAGE, run("--config", incomplete.toString(), "a"));
        assertTrue(err().contains("The target configuration is refused") && err().contains("postgres.driver"), err());
        assertFalse(err().contains("Usage: rawdata-copy"), err());
    }

    /**
     * A store that does not answer when the tool starts may answer the next time: exit 1, run again; the arguments
     * were right, so no usage text.
     */
    @Test
    void aStoreThatDoesNotAnswerAtTheStartIsRunAgain() throws Exception {
        Path down = config(filesystem("source"), Map.of(RawdataClient.PROVIDER_KEY, "postgres",
                "postgres.driver.host", "127.0.0.1", "postgres.driver.port", "1", "postgres.driver.user", "u",
                "postgres.driver.password", "p", "postgres.driver.database", "d"));
        assertEquals(RawdataCopyTool.FAILED, run("--config", down.toString(), "a"));
        assertTrue(err().contains("Cannot open the target store") && err().contains("run again"), err());
        assertFalse(err().contains("Usage: rawdata-copy"), "the arguments were right: " + err());
    }

    /**
     * Keys that start with neither prefix are refused before anything is copied: a misspelt prefix would drop a key
     * without a word. Target limits below the source's are warned about; what fits is copied.
     */
    @Test
    void strayKeysAndLowerTargetLimitsAreRefusedUpFront() throws Exception {
        Map<String, String> source = filesystem("source");
        publish(source, "a", 0, 3);
        Map<String, String> target = filesystem("target");
        Path stray = config(source, target);
        Files.writeString(stray, Files.readString(stray) + "\nsorce.filesystem.storage-folder=/elsewhere\n");
        assertEquals(RawdataCopyTool.USAGE, run("--config", stray.toString(), "a"));
        assertTrue(err().contains("[sorce.filesystem.storage-folder]"), err());
        assertTrue(read(target, "a").isEmpty(), "nothing copied");
        Map<String, String> lower = new HashMap<>(target);
        lower.put("rawdata.limits.max-position-bytes", "100");
        assertEquals(RawdataCopyTool.OK, run("--config", config(source, lower).toString(), "--idle-timeout-ms", "100", "a"), err());
        assertTrue(err().contains("warning: target.rawdata.limits.max-position-bytes (100) is below the source's (2000)"), err());
        assertEquals(3, read(target, "a").size(), "what fits is copied");
    }

    /**
     * A message the target refuses (larger than its publish limit) fails with exit 3: running again would fail the
     * same way. The lower limit is warned about up front.
     */
    @Test
    void aMessageTheTargetRefusesExitsWithRefused() throws Exception {
        Map<String, String> source = filesystem("source");
        Map<String, String> target = new HashMap<>(filesystem("target"));
        target.put("rawdata.limits.max-position-bytes", "100");
        target.put("rawdata.limits.max-publish-bytes", "1000");
        try (RawdataClient client = RawdataClient.create(source); RawdataProducer producer = client.producer("a")) {
            producer.publish(RawdataMessage.builder().position("large").put("payload", new byte[5000]).build());
        }
        assertEquals(RawdataCopyTool.REFUSED, run("--config", config(source, target).toString(), "--idle-timeout-ms", "100", "a"));
        assertTrue(err().contains("warning: target.rawdata.limits.max-publish-bytes (1000)"), err());
        assertTrue(err().contains("copy refused") && err().contains("IllegalArgumentException"), err());
    }

    /**
     * A source topic with no messages is said so on the report line: a misspelt topic does not pass as copied.
     */
    @Test
    void anEmptySourceTopicIsReported() throws Exception {
        Path config = config(filesystem("source"), filesystem("target"));
        assertEquals(RawdataCopyTool.OK, run("--config", config.toString(), "--idle-timeout-ms", "100", "nosuchtopic"), err());
        assertTrue(out().contains("0 messages (the source topic has no messages"), out());
    }

    /**
     * A copy that fails names its topic; the topics before it are copied.
     */
    @Test
    void aFailedCopyNamesItsTopic() throws Exception {
        Map<String, String> source = filesystem("source");
        publish(source, "good", 0, 3);
        Path broken = folder.resolve("source").resolve("broken").resolve("segments");
        Files.createDirectories(broken);
        Files.writeString(broken.resolve("0000000000000000000.avro"), "not an Avro file");
        Path config = config(source, filesystem("target"));
        assertEquals(RawdataCopyTool.FAILED, run("--config", config.toString(), "--idle-timeout-ms", "100", "good", "broken"));
        assertEquals("good -> good: 3 messages\n", out().replace(System.lineSeparator(), "\n"));
        assertTrue(err().contains("broken -> broken: copy failed; run again to continue"), err());
    }

    /**
     * A start point later than the target's last id is where the copy starts, and the report says so.
     */
    @Test
    void aStartPointLaterThanTheTargetsLastIdWins() throws Exception {
        Map<String, String> source = filesystem("source");
        Map<String, String> target = filesystem("target");
        long base = System.currentTimeMillis() - 100_000;
        try (RawdataClient client = RawdataClient.create(source); RawdataProducer producer = client.producer("a")) {
            for (int i = 0; i < 10; i++) {
                producer.publish(RawdataMessage.builder().id(RawdataIds.beginningOf(base + 1000L * i)).position("m" + i).build());
            }
        }
        Path config = config(source, target);
        UUID early = RawdataIds.beginningOf(base + 2000);
        UUID late = RawdataIds.beginningOf(base + 7000);
        assertEquals(RawdataCopyTool.OK, run("--config", config.toString(), "--idle-timeout-ms", "100", "--from-time", String.valueOf(base + 8000), "a"), err());
        assertEquals("a -> a: 2 messages from " + RawdataIds.beginningOf(base + 8000) + "\n", out().replace(System.lineSeparator(), "\n"));
        assertEquals(RawdataCopyTool.OK, run("--config", config.toString(), "--idle-timeout-ms", "100", "--from-id", early.toString(), "a"), err());
        assertTrue(out().startsWith("a -> a: 0 messages after "), "the target's later last id wins: " + out());
        assertEquals(List.of("m8", "m9"), read(target, "a").stream().map(RawdataMessage::position).toList());
        assertTrue(RawdataIds.ORDER.compare(late, early) > 0);
    }

    /**
     * A target that has messages, and a start point after its last id: the copy starts at the start point, not after
     * the target's last id, and the report says so.
     */
    @Test
    void aStartPointAfterTheTargetsLastIdStartsThere() throws Exception {
        Map<String, String> source = filesystem("source");
        Map<String, String> target = filesystem("target");
        long base = System.currentTimeMillis() - 100_000;
        try (RawdataClient client = RawdataClient.create(source); RawdataProducer producer = client.producer("a")) {
            for (int i = 0; i < 10; i++) {
                producer.publish(RawdataMessage.builder().id(RawdataIds.beginningOf(base + 1000L * i)).position("m" + i).build());
            }
        }
        Path config = config(source, target);
        UUID third = RawdataIds.beginningOf(base + 2000);
        assertEquals(RawdataCopyTool.OK, run("--config", config.toString(), "--idle-timeout-ms", "100",
                "--from-time", String.valueOf(base), "a"), err());
        out();
        try (RawdataClient client = RawdataClient.create(target); RawdataProducer producer = client.producer("a")) {
            producer.publish(RawdataMessage.builder().id(third).position("m2").build()); // the same message: a no-op
        }
        UUID later = RawdataIds.beginningOf(base + 7000);
        assertEquals(RawdataCopyTool.OK, run("--config", config.toString(), "--idle-timeout-ms", "100",
                "--from-time", String.valueOf(base + 7000), "a"), err());
        assertTrue(out().startsWith("a -> a: 0 messages after "), "the target already holds everything: " + out());
        Map<String, String> fresh = filesystem("fresh");
        try (RawdataClient client = RawdataClient.create(fresh); RawdataProducer producer = client.producer("a")) {
            producer.publish(RawdataMessage.builder().id(third).position("m2").build());
        }
        assertEquals(RawdataCopyTool.OK, run("--config", config(source, fresh).toString(), "--idle-timeout-ms", "100",
                "--from-time", String.valueOf(base + 7000), "a"), err());
        assertEquals("a -> a: 3 messages from " + later + "\n", out().replace(System.lineSeparator(), "\n"),
                "a start point after the target's last id wins");
        assertEquals(List.of("m2", "m7", "m8", "m9"), read(fresh, "a").stream().map(RawdataMessage::position).toList());
    }

    /**
     * A run killed while its last window was still in the target's upload buffer: the next run's producer uploads
     * that window, and the copy resumes after it, so the report counts only what this run copied.
     */
    @Test
    void aRunAfterAKilledOneResumesAfterTheWindowItLeft() throws Exception {
        Map<String, String> source = filesystem("source");
        Map<String, String> target = filesystem("target");
        publish(source, "a", 0, 10);
        List<RawdataMessage> messages = read(source, "a");
        // the killed run: it wrote five messages to its window, which never reached the store
        Map<String, String> killed = new LinkedHashMap<>(filesystem("killed"));
        killed.put("avro-file.max.seconds", "3600");
        Path killedBuffer = Path.of(killed.get("local-temp-folder"));
        try (RawdataClient client = RawdataClient.create(killed); RawdataProducer producer = client.producer("a")) {
            producer.publish(messages.subList(0, 5));
            Path window;
            try (Stream<Path> files = Files.walk(killedBuffer)) {
                window = files.filter(file -> file.getFileName().toString().endsWith(".window.avro")).findFirst().orElseThrow();
            }
            Path left = Path.of(target.get("local-temp-folder")).resolve(killedBuffer.relativize(window));
            Files.createDirectories(left.getParent());
            Files.copy(window, left); // the window as the disk holds it, in the target's upload buffer
        }
        assertEquals(RawdataCopyTool.OK, run("--config", config(source, target).toString(), "--idle-timeout-ms", "100", "a"), err());
        assertEquals("a -> a: 5 messages after " + messages.get(4).id() + "\n", out().replace(System.lineSeparator(), "\n"));
        assertEquals(messages.stream().map(RawdataMessage::position).toList(),
                read(target, "a").stream().map(RawdataMessage::position).toList(), "each message once, in order");
    }

    /**
     * The error line names a failure's causes and suppressed failures, and a failure without a message.
     */
    @Test
    void aFailureIsDescribedWithItsCausesAndSuppressedFailures() {
        IllegalStateException failure = new IllegalStateException("outer", new java.io.IOException("disk"));
        failure.addSuppressed(new RuntimeException());
        String described = RawdataCopyTool.describe(failure);
        assertTrue(described.startsWith("IllegalStateException: outer"), described);
        assertTrue(described.contains("suppressed: RuntimeException"), described);
        assertTrue(described.contains("caused by: IOException: disk"), described);
        assertFalse(described.contains("null"), described);
    }

    @Test
    void helpShowsTheUsage() {
        assertEquals(RawdataCopyTool.OK, run("--help"));
        assertTrue(out().startsWith("Usage: rawdata-copy"), out());
    }

    @Test
    void javaUtilLoggingGoesToSlf4jOnce() {
        run("--help");
        run("--help");
        assertTrue(SLF4JBridgeHandler.isInstalled());
        java.util.logging.Handler[] handlers = java.util.logging.Logger.getLogger("").getHandlers();
        assertEquals(1, handlers.length, "one handler on the root logger, the bridge");
        assertFalse(handlers[0] instanceof java.util.logging.ConsoleHandler);
    }
}

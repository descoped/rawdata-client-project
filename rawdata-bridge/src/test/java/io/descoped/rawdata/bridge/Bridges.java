package io.descoped.rawdata.bridge;

import io.descoped.rawdata.api.RawdataClient;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Configurations of the {@code bridge} provider for the tests.
 */
final class Bridges {

    private Bridges() {
    }

    /**
     * The bridge provider running the given provider's configuration in a bridge process. The bridge runs with this
     * JVM's agents (JaCoCo's, under the coverage profile), so that its coverage counts, and logs to a file of its own
     * in the folder {@code rawdata.bridge.test-logs} names (the build's {@code target/bridge-logs}): its standard error
     * is this JVM's, which the build would print, and the tests make failures on purpose.
     */
    static Map<String, String> through(Map<String, String> provider) {
        Map<String, String> configuration = new HashMap<>(provider);
        configuration.put(BridgeRawdataClient.PROVIDER, provider.get(RawdataClient.PROVIDER_KEY));
        configuration.put(RawdataClient.PROVIDER_KEY, "bridge");
        List<String> options = new ArrayList<>();
        Arrays.stream(ProcessHandle.current().info().arguments().orElse(new String[0]))
                .filter(argument -> argument.startsWith("-javaagent:")).forEach(options::add);
        String logs = System.getProperty("rawdata.bridge.test-logs");
        if (logs != null) {
            if (logs.chars().anyMatch(Character::isWhitespace)) { // the options are split at white space
                System.err.println("The bridge processes log to standard error: their log folder's path has white space, "
                        + logs);
            } else {
                options.add("-Dorg.slf4j.simpleLogger.logFile=" + logFile(Path.of(logs)));
            }
        }
        if (!options.isEmpty()) {
            configuration.put(BridgeRawdataClient.JAVA_OPTIONS, String.join(" ", options));
        }
        return configuration;
    }

    private static Path logFile(Path folder) {
        try {
            return Files.createDirectories(folder).resolve("bridge-" + UUID.randomUUID() + ".log");
        } catch (IOException e) {
            throw new UncheckedIOException("Creating " + folder + " failed", e);
        }
    }
}

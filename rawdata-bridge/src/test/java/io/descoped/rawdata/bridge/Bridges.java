package io.descoped.rawdata.bridge;

import io.descoped.rawdata.api.RawdataClient;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Configurations of the {@code bridge} provider for the tests.
 */
final class Bridges {

    private Bridges() {
    }

    /**
     * The bridge provider running the given provider's configuration in a bridge process. The bridge runs with this
     * JVM's agents (JaCoCo's, under the coverage profile), so that its coverage counts.
     */
    static Map<String, String> through(Map<String, String> provider) {
        Map<String, String> configuration = new HashMap<>(provider);
        configuration.put(BridgeRawdataClient.PROVIDER, provider.get(RawdataClient.PROVIDER_KEY));
        configuration.put(RawdataClient.PROVIDER_KEY, "bridge");
        String agents = Arrays.stream(ProcessHandle.current().info().arguments().orElse(new String[0]))
                .filter(argument -> argument.startsWith("-javaagent:")).collect(Collectors.joining(" "));
        if (!agents.isEmpty()) {
            configuration.put(BridgeRawdataClient.JAVA_OPTIONS, agents);
        }
        return configuration;
    }
}

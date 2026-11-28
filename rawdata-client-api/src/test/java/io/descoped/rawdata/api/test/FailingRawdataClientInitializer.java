package io.descoped.rawdata.api.test;

import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.api.RawdataClientInitializer;
import io.descoped.rawdata.api.RawdataException;
import io.descoped.service.provider.api.ProviderName;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;

/**
 * A provider for the start-up tests: {@code test.fail} names what {@code initialize} throws, as a provider's libraries
 * would.
 */
@ProviderName("failing")
public class FailingRawdataClientInitializer implements RawdataClientInitializer {

    /**
     * The key that names the failure.
     */
    static final String FAIL = "test.fail";

    /**
     * For the service loader.
     */
    public FailingRawdataClientInitializer() {
        // nothing to set up
    }

    @Override
    public RawdataClient initialize(Map<String, String> configuration) {
        String fail = configuration.getOrDefault(FAIL, "");
        switch (fail) {
            case "io":
                throw new UncheckedIOException(new IOException("test: the store does not answer"));
            case "state":
                throw new IllegalStateException("test: a library failed");
            case "argument":
                throw new IllegalArgumentException("test: Configuration 'test.fail' is wrong");
            case "rawdata":
                throw new RawdataException("test: the provider's own failure");
            default:
                return RawdataClient.create(Map.of(RawdataClient.PROVIDER_KEY, "memory"));
        }
    }
}

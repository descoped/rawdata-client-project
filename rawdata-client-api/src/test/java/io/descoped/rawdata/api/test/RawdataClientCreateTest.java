package io.descoped.rawdata.api.test;

import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.api.RawdataException;
import io.descoped.service.provider.api.ProviderException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RawdataClientCreateTest {

    @Test
    void builtInProvidersAreFound() {
        for (String provider : new String[]{"memory", "discard"}) {
            try (RawdataClient client = RawdataClient.create(Map.of(RawdataClient.PROVIDER_KEY, provider))) {
                assertFalse(client.isClosed());
            }
        }
    }

    @Test
    void missingProviderIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> RawdataClient.create(Map.of()));
        Map<String, String> blank = Map.of(RawdataClient.PROVIDER_KEY, " ");
        assertThrows(IllegalArgumentException.class, () -> RawdataClient.create(blank));
        assertThrows(NullPointerException.class, () -> RawdataClient.create(null));
    }

    /**
     * A provider's failure at start is one of two types in every provider: IllegalArgumentException for a wrong
     * configuration, RawdataException for anything else, naming the provider and keeping the cause.
     */
    @ParameterizedTest
    @ValueSource(strings = {"io", "state"})
    void aProvidersFailureAtStartIsARawdataException(String fail) {
        Map<String, String> configuration = Map.of(RawdataClient.PROVIDER_KEY, "failing", "test.fail", fail);
        RawdataException failed = assertThrows(RawdataException.class, () -> RawdataClient.create(configuration));
        assertTrue(failed.getMessage().contains("'failing'") && failed.getMessage().contains("test:"), failed.getMessage());
        assertInstanceOf(RuntimeException.class, failed.getCause());
        assertTrue(failed.getCause().getMessage().contains("test:"), "the cause is kept");
    }

    @Test
    void aWrongConfigurationAndTheProvidersOwnExceptionPassThrough() {
        Map<String, String> argument = Map.of(RawdataClient.PROVIDER_KEY, "failing", "test.fail", "argument");
        IllegalArgumentException wrong = assertThrows(IllegalArgumentException.class, () -> RawdataClient.create(argument));
        assertTrue(wrong.getMessage().startsWith("test:"), "unchanged: " + wrong.getMessage());
        Map<String, String> rawdata = Map.of(RawdataClient.PROVIDER_KEY, "failing", "test.fail", "rawdata");
        RawdataException own = assertThrows(RawdataException.class, () -> RawdataClient.create(rawdata));
        assertTrue(own.getMessage().startsWith("test:"), "unchanged: " + own.getMessage());
        assertNull(own.getCause());
    }

    @Test
    void unknownProviderIsReported() {
        Map<String, String> unknown = Map.of(RawdataClient.PROVIDER_KEY, "no-such-provider");
        assertThrows(ProviderException.class, () -> RawdataClient.create(unknown));
    }
}

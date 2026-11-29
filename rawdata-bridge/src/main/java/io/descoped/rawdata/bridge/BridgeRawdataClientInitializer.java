package io.descoped.rawdata.bridge;

import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.api.RawdataClientInitializer;
import io.descoped.service.provider.api.ProviderName;

import java.util.Map;

/**
 * The {@code bridge} provider: a {@link BridgeRawdataClient}, the client of a rawdata bridge process.
 */
@ProviderName("bridge")
public class BridgeRawdataClientInitializer implements RawdataClientInitializer {

    /**
     * Creates the initializer; called by the service loader.
     */
    public BridgeRawdataClientInitializer() {
        // nothing to set up: the client is created in initialize
    }

    @Override
    public RawdataClient initialize(Map<String, String> configuration) {
        return new BridgeRawdataClient(configuration);
    }
}

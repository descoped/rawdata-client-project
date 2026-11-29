package io.descoped.rawdata.bridge;

import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.tck.RawdataClientContractTest;

import java.util.Map;

/**
 * The contract tests, unchanged, through a bridge process running the {@code memory} provider.
 */
class BridgeMemoryContractTest extends RawdataClientContractTest {

    @Override
    protected Map<String, String> configuration() {
        return Bridges.through(Map.of(RawdataClient.PROVIDER_KEY, "memory"));
    }

    /**
     * Each bridge is a process with a memory client of its own.
     */
    @Override
    protected boolean clientsShareTheStore() {
        return false;
    }

    @Override
    protected Map<String, String> missingStoreConfiguration() {
        return null; // the memory provider has no store that can be missing
    }

    @Override
    protected PublishHold holdPublishes(RawdataClient client, String topic) {
        return null; // a publish to memory waits on nothing a test can hold
    }
}

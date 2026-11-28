package io.descoped.rawdata.tck.test;

import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.tck.RawdataClientContractTest;

import java.util.Map;

class MemoryContractTest extends RawdataClientContractTest {

    @Override
    protected Map<String, String> configuration() {
        return Map.of(RawdataClient.PROVIDER_KEY, "memory");
    }

    /**
     * A memory client keeps its own topics, so there is no second client on the same store.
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

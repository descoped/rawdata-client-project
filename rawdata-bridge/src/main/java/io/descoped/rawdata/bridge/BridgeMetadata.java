package io.descoped.rawdata.bridge;

import io.descoped.rawdata.api.RawdataMetadataClient;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * A topic's metadata in the bridge; every call goes to the bridge.
 */
final class BridgeMetadata implements RawdataMetadataClient {

    private final BridgeRawdataClient client;
    private final String topic;

    BridgeMetadata(BridgeRawdataClient client, String topic) {
        this.client = client;
        this.topic = topic;
    }

    @Override
    public String topic() {
        return topic;
    }

    @Override
    public Set<String> keys() {
        client.checkOpen();
        ProtoReader keys = client.call(Protocol.METADATA_KEYS, new ProtoWriter().string(Protocol.TOPIC, topic)).message();
        Set<String> result = new LinkedHashSet<>();
        while (keys.next()) {
            if (keys.field() == Protocol.KEYS) {
                result.add(keys.string());
            } else {
                keys.skip();
            }
        }
        return Collections.unmodifiableSet(result);
    }

    @Override
    public byte[] get(String key) {
        client.checkOpen();
        RawdataMetadataClient.requireValidKey(key);
        ProtoReader value = client.call(Protocol.METADATA_GET,
                new ProtoWriter().string(Protocol.TOPIC, topic).string(Protocol.METADATA_KEY, key)).message();
        byte[] result = null;
        while (value.next()) {
            if (value.field() == Protocol.VALUE) {
                result = value.bytes();
            } else {
                value.skip();
            }
        }
        return result;
    }

    @Override
    public RawdataMetadataClient put(String key, byte[] value) {
        client.checkOpen();
        RawdataMetadataClient.requireValidKey(key);
        client.call(Protocol.METADATA_PUT, new ProtoWriter().string(Protocol.TOPIC, topic).string(Protocol.METADATA_KEY, key)
                .bytes(Protocol.METADATA_VALUE, value));
        return this;
    }

    @Override
    public RawdataMetadataClient remove(String key) {
        client.checkOpen();
        RawdataMetadataClient.requireValidKey(key);
        client.call(Protocol.METADATA_REMOVE, new ProtoWriter().string(Protocol.TOPIC, topic).string(Protocol.METADATA_KEY, key));
        return this;
    }
}

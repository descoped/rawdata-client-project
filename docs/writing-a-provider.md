---
title: "Writing a provider"
description: "The provider service, the base classes, the AvroStore and the contract tests a new provider passes."
order: 9
section: "Developing"
---

# Writing a provider

A provider is a `RawdataClientInitializer` that the service loader finds, named with `@ProviderName`:

```java
@ProviderName("mystore")
public final class MyStoreRawdataClientInitializer implements RawdataClientInitializer {

    public MyStoreRawdataClientInitializer() {
    }

    @Override
    public Set<String> configurationKeys() {
        return Set.of("mystore.url");          // the required keys; RawdataClient.create refuses a configuration without them
    }

    @Override
    public RawdataClient initialize(Map<String, String> configuration) {
        return new MyStoreRawdataClient(configuration.get("mystore.url"));
    }
}
```

Register it both ways, so it works on the module path and the class path:

```java
module com.example.rawdata.mystore {
    requires io.descoped.rawdata.api;

    provides io.descoped.rawdata.api.RawdataClientInitializer with com.example.rawdata.mystore.MyStoreRawdataClientInitializer;
}
```

and `META-INF/services/io.descoped.rawdata.api.RawdataClientInitializer` with the class name. Applications then use
it with `rawdata.client.provider=mystore`.

## The base classes

`io.descoped.rawdata.api.spi` has the parts every provider that reads its store in batches needs:

- `RawdataLimits`: the limits of a publish. Read them in `initialize` with `RawdataLimits.of(configuration)`, before
  you open anything, so a bad value fails the start; pass them to your producer.
- `OrderedRawdataProducer`: argument checks, the limits, `publishAsync`, closing, and `withIds(batch, lastId)`, which gives ids
  after the topic's greatest id and keeps given ones. You implement `write(batch)`: find the topic's greatest id,
  call `withIds`, leave out the messages already in the topic, and write the rest, all or nothing. If another process
  wrote the topic since this client last did, throw `RawdataWriterConflictException` and write nothing. Find it
  whatever ids that process gave: one that gave only ids below the topic's greatest leaves the greatest id where it
  was, and the TCK checks this (`aSecondWriterThatGivesALowerIdIsFoundToo`).
- `RawdataDuplicates`: the unique-id rule. `distinct` leaves out a message repeated within the call and refuses two
  different ones with one id; `same` tells whether a given message is the one stored under its id. Only an id at or
  below the topic's greatest can be taken. A different message under a taken id fails the call with
  `RawdataDuplicateIdException`.
- `PollingRawdataConsumer`: the receive loop, waking, `receiveAsync`, `seek` and closing. You implement
  `fill(buffer)`, which reads the messages after the last one read, and `reposition(timestamp)`.

How `postgres` and the Avro engine notice another writer is in
[architecture: ids and the order of a topic](architecture.md#ids-and-the-order-of-a-topic). For a store of files or
objects, implement `AvroStore` instead; see below.

## A store of files or objects: `AvroStore`

`rawdata-client-provider-avro` has the whole client for stores that keep files or objects: `AvroRawdataClient`. It
handles the [upload window](modules/rawdata-client-provider-avro.md#upload-window), segments, ids, ordering, recovery,
consumers and metadata. A provider only implements `AvroStore` (`io.descoped.rawdata.provider.avro`) and passes it to
the client:

```java
@Override
public RawdataClient initialize(Map<String, String> configuration) {
    String bucket = AvroConfiguration.required(configuration, "mystore.bucket");
    long pollInterval = AvroConfiguration.pollIntervalMillis(configuration, "mystore.listing.min-interval-seconds", 1);
    AvroUploadWindow window = AvroUploadWindow.of(configuration); // local-temp-folder and the avro-file.* keys
    RawdataLimits limits = RawdataLimits.of(configuration);       // rawdata.limits.*, the same in every provider
    return new AvroRawdataClient(new MyAvroStore(bucket), window, limits, pollInterval);
}
```

What each method must do, above all the conditional `create` through which the engine notices another writer
(an upload followed by a check would overwrite that writer's segment), is in
[Avro engine: the store](modules/rawdata-client-provider-avro.md#the-store-avrostore).

The [`filesystem`](modules/rawdata-client-provider-filesystem.md), [`gcs`](modules/rawdata-client-provider-gcs.md) and
[`s3`](modules/rawdata-client-provider-s3.md) stores are short examples.

## The contract tests

A provider is compliant when it passes the shared tests unchanged. Add `rawdata-client-tck` as a test dependency
and extend `RawdataClientContractTest` with your configuration:

```java
class MyStoreContractTest extends RawdataClientContractTest {

    @Override
    protected Map<String, String> configuration() {
        return Map.of(RawdataClient.PROVIDER_KEY, "mystore", "mystore.url", TestStore.url());
    }

    @Override
    protected Map<String, String> missingStoreConfiguration() {
        return Map.of(RawdataClient.PROVIDER_KEY, "mystore", "mystore.url", TestStore.url() + "/no-such-store");
    }

    @Override
    protected PublishHold holdPublishes(RawdataClient client, String topic) {
        return TestStore.lockTopic(topic); // a publish of the topic waits until the hold is closed
    }
}
```

The hooks and their defaults are in [TCK: hooks](modules/rawdata-client-tck.md#hooks); a provider on
the Avro engine extends `AvroClientContractTest` instead, and its store passes `AvroStoreContractTest`
([what `AvroClientContractTest` adds](modules/rawdata-client-tck.md#what-avroclientcontracttest-adds)).

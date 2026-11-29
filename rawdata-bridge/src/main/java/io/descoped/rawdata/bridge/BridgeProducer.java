package io.descoped.rawdata.bridge;

import io.descoped.rawdata.api.RawdataClosedException;
import io.descoped.rawdata.api.RawdataMessage;
import io.descoped.rawdata.api.RawdataProducer;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A producer in the bridge. Its publishes run in the bridge in the order they are sent, also asynchronous ones, and
 * closing it waits behind them.
 */
final class BridgeProducer implements RawdataProducer {

    private final BridgeRawdataClient client;
    private final String topic;
    private final long handle;
    private final AtomicBoolean closed = new AtomicBoolean();

    BridgeProducer(BridgeRawdataClient client, String topic, long handle) {
        this.client = client;
        this.topic = topic;
        this.handle = handle;
    }

    @Override
    public String topic() {
        return topic;
    }

    @Override
    public void publish(RawdataMessage... messages) throws RawdataClosedException {
        BridgeRawdataClient.await(send(messages));
    }

    @Override
    public CompletableFuture<Void> publishAsync(RawdataMessage... messages) {
        CompletableFuture<Void> published = new CompletableFuture<>();
        try {
            send(messages).whenComplete((result, failure) -> {
                if (failure == null) {
                    published.complete(null);
                } else {
                    published.completeExceptionally(BridgeRawdataClient.unwrap(failure));
                }
            });
        } catch (RuntimeException e) {
            published.completeExceptionally(e);
        }
        return published;
    }

    private CompletableFuture<BridgeConnection.Result> send(RawdataMessage... messages) {
        Objects.requireNonNull(messages, "messages");
        checkOpen();
        ProtoWriter publish = new ProtoWriter().number(Protocol.HANDLE, handle);
        for (RawdataMessage message : messages) {
            publish.message(Protocol.PUBLISH_MESSAGES, Protocol.message(Objects.requireNonNull(message, "message")));
        }
        return client.connection().send(Protocol.PUBLISH, publish);
    }

    private void checkOpen() {
        if (isClosed()) {
            throw new RawdataClosedException("The producer of '" + topic + "' is closed");
        }
    }

    @Override
    public boolean isClosed() {
        return closed.get() || client.isClosed();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true) && !client.isClosed()) {
            BridgeRawdataClient.await(client.connection().send(Protocol.CLOSE_HANDLE, new ProtoWriter().number(Protocol.HANDLE, handle)));
        }
    }
}

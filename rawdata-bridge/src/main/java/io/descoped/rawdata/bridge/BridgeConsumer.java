package io.descoped.rawdata.bridge;

import io.descoped.rawdata.api.RawdataClosedException;
import io.descoped.rawdata.api.RawdataConsumer;
import io.descoped.rawdata.api.RawdataMessage;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A consumer in the bridge, which keeps no messages of its own: each receive asks the bridge, one at a time, and
 * acknowledges the batch it delivered with the next. A receive that is interrupted, times out or is cancelled while
 * its request is in the bridge delivers nothing and acknowledges nothing, so the bridge answers those messages again; a
 * receive waiting when a seek comes is answered empty. {@link #receive} asks for one message per request; for
 * throughput, {@link #receiveUpTo} asks for a batch.
 */
final class BridgeConsumer implements RawdataConsumer {

    /**
     * How long an asynchronous receive waits in the bridge at a time, so a cancelled one frees its thread soon.
     */
    static final long SLICE_MILLIS = 1000;
    private static final Duration LONGEST = Duration.ofDays(365);

    private final BridgeRawdataClient client;
    private final String topic;
    private final long handle;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ReentrantLock turn = new ReentrantLock();
    private long delivered; // guarded by turn: the last batch delivered, acknowledged with the next receive

    BridgeConsumer(BridgeRawdataClient client, String topic, long handle) {
        this.client = client;
        this.topic = topic;
        this.handle = handle;
    }

    @Override
    public String topic() {
        return topic;
    }

    @Override
    public RawdataMessage receive(int timeout, TimeUnit unit) throws InterruptedException, RawdataClosedException {
        checkOpen();
        List<RawdataMessage> messages = take(1, unit.toNanos(timeout), null);
        return messages.isEmpty() ? null : messages.get(0);
    }

    /**
     * Takes one batch, in one request to the bridge.
     */
    @Override
    public List<RawdataMessage> receiveUpTo(int maxMessages, Duration timeout) throws InterruptedException {
        if (maxMessages < 1) {
            throw new IllegalArgumentException("maxMessages must be 1 or more: " + maxMessages);
        }
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must not be negative: " + timeout);
        }
        checkOpen();
        return take(maxMessages, (timeout.compareTo(LONGEST) > 0 ? LONGEST : timeout).toNanos(), null);
    }

    /**
     * Asks the bridge until a batch comes or the time is up. For an asynchronous receive, the message is handed to its
     * future while this consumer's turn is held, and acknowledged only if the future took it.
     *
     * @return the batch delivered, or empty
     */
    private List<RawdataMessage> take(int max, long timeoutNanos, CompletableFuture<RawdataMessage> future)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeoutNanos;
        turn.lockInterruptibly();
        try {
            for (boolean first = true; ; first = false) {
                checkOpen();
                long remaining = deadline - System.nanoTime();
                if (!first && remaining <= 0 || future != null && future.isDone()) {
                    return List.of();
                }
                Batch batch = ask(max, TimeUnit.NANOSECONDS.toMillis(Math.max(0, remaining)));
                if (!batch.messages.isEmpty() && (future == null || future.complete(batch.messages.get(0)))) {
                    delivered = batch.number;
                    return batch.messages;
                }
            }
        } finally {
            turn.unlock();
        }
    }

    /**
     * A {@code Messages} answer: its messages and its batch number.
     */
    private static final class Batch {
        final List<RawdataMessage> messages = new ArrayList<>();
        long number;
    }

    private Batch ask(int max, long timeoutMillis) throws InterruptedException {
        ProtoWriter receive = new ProtoWriter().number(Protocol.HANDLE, handle).number(Protocol.RECEIVE_MAX_MESSAGES, max)
                .number(Protocol.RECEIVE_TIMEOUT_MILLIS, timeoutMillis).number(Protocol.RECEIVE_ACK, delivered);
        ProtoReader answer;
        try {
            answer = client.connection().send(Protocol.RECEIVE, receive).get().message();
        } catch (ExecutionException e) {
            throw isClosed() ? closed() : BridgeRawdataClient.unwrap(e.getCause());
        }
        Batch batch = new Batch();
        while (answer.next()) {
            if (answer.field() == Protocol.MESSAGES) {
                batch.messages.add(Protocol.message(answer.message()));
            } else if (answer.field() == Protocol.MESSAGES_BATCH) {
                batch.number = answer.number();
            } else {
                answer.skip();
            }
        }
        return batch;
    }

    @Override
    public CompletableFuture<? extends RawdataMessage> receiveAsync() {
        checkOpen();
        CompletableFuture<RawdataMessage> result = new CompletableFuture<>();
        try {
            client.threads().execute(() -> receiveInto(result));
        } catch (RejectedExecutionException e) {
            result.completeExceptionally(closed());
        }
        return result;
    }

    private void receiveInto(CompletableFuture<RawdataMessage> result) {
        try {
            while (!result.isDone()) {
                checkOpen();
                take(1, TimeUnit.MILLISECONDS.toNanos(SLICE_MILLIS), result); // completes the result itself
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // the client is closing
            result.completeExceptionally(closed());
        } catch (RuntimeException e) {
            result.completeExceptionally(e);
        } catch (Error e) { // NOSONAR: the task's entry point; the caller's future gets the Error, which is rethrown
            result.completeExceptionally(e);
            throw e;
        }
    }

    /**
     * Seeks in the bridge, which answers a receive that waits empty; it does not wait for this consumer's turn.
     */
    @Override
    public void seek(long timestamp) {
        checkOpen();
        client.call(Protocol.SEEK, new ProtoWriter().number(Protocol.HANDLE, handle).number(Protocol.SEEK_TIMESTAMP, timestamp));
    }

    private RawdataClosedException closed() {
        return new RawdataClosedException("The consumer of '" + topic + "' is closed");
    }

    private void checkOpen() {
        if (isClosed()) {
            throw closed();
        }
    }

    @Override
    public boolean isClosed() {
        return closed.get() || client.isClosed();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true) && !client.isClosed()) {
            client.call(Protocol.CLOSE_HANDLE, new ProtoWriter().number(Protocol.HANDLE, handle));
        }
    }
}

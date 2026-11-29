package io.descoped.rawdata.bridge;

import io.descoped.rawdata.api.RawdataClosedException;
import io.descoped.rawdata.api.RawdataConsumer;
import io.descoped.rawdata.api.RawdataMessage;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A consumer in the bridge. It asks the bridge for up to {@link #BATCH} messages at a time and keeps them until they
 * are received, so a burst of messages takes a few round trips. A request waits in the bridge at most {@link #SLICE_MILLIS}:
 * a seek waits at most that long behind a receive, and messages the bridge read before a seek are dropped, as a seek
 * drops what a consumer has read ahead. A receive that is interrupted, or whose time is up, leaves its request to
 * finish; what it brings is kept for the next receive, so no message the bridge took is lost.
 */
final class BridgeConsumer implements RawdataConsumer {

    static final int BATCH = 256;
    static final long SLICE_MILLIS = 1000;

    private final BridgeRawdataClient client;
    private final String topic;
    private final long handle;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ReentrantLock turn = new ReentrantLock();
    private final Deque<RawdataMessage> buffer = new ArrayDeque<>(); // guarded by itself
    private long generation; // guarded by buffer: increased by each seek
    private CompletableFuture<Void> asking; // guarded by turn: the request in the bridge, if any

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
        return take(unit.toNanos(timeout), null);
    }

    /**
     * Takes the next message, waiting at most the timeout. For an asynchronous receive, the message is handed to its
     * future while this consumer's turn is held, and kept for the next receive if the future is done meanwhile
     * (cancelled or timed out), so no other receive passes it.
     *
     * @return the message, or null if none came in time (or the future was done)
     */
    private RawdataMessage take(long timeoutNanos, CompletableFuture<RawdataMessage> future) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutNanos;
        turn.lockInterruptibly();
        try {
            boolean asked = false;
            for (; ; ) {
                checkOpen();
                if (future != null && future.isDone()) {
                    return null;
                }
                RawdataMessage message = poll();
                if (message != null) {
                    return handOver(message, future);
                }
                CompletableFuture<Void> request = asking;
                if (request == null || request.isDone()) {
                    long remaining = deadline - System.nanoTime();
                    if (asked && remaining <= 0) {
                        return null;
                    }
                    request = ask(TimeUnit.NANOSECONDS.toMillis(Math.max(0, remaining)));
                    asking = request;
                    asked = true;
                }
                awaitUnlocked(request);
            }
        } finally {
            turn.unlock();
        }
    }

    /**
     * The message for a receive; for an asynchronous one, handed to its future, or kept for the next receive if the
     * future is done meanwhile (cancelled or timed out).
     */
    private RawdataMessage handOver(RawdataMessage message, CompletableFuture<RawdataMessage> future) {
        if (future == null || future.complete(message)) {
            return message;
        }
        synchronized (buffer) {
            buffer.addFirst(message);
        }
        return null;
    }

    /**
     * Waits for the request in the bridge without holding the turn, so a seek can go meanwhile.
     */
    private void awaitUnlocked(CompletableFuture<Void> request) throws InterruptedException {
        turn.unlock();
        try {
            request.get();
        } catch (ExecutionException e) {
            throw isClosed() ? closed() : BridgeRawdataClient.unwrap(e.getCause());
        } finally {
            turn.lock();
        }
    }

    private RawdataClosedException closed() {
        return new RawdataClosedException("The consumer of '" + topic + "' is closed");
    }

    private RawdataMessage poll() {
        synchronized (buffer) {
            return buffer.pollFirst();
        }
    }

    /**
     * Asks the bridge for messages, waiting there at most the slice; what comes is kept in the buffer, unless a seek
     * came first.
     */
    private CompletableFuture<Void> ask(long timeoutMillis) {
        long asked;
        synchronized (buffer) {
            asked = generation;
        }
        ProtoWriter receive = new ProtoWriter().number(Protocol.HANDLE, handle).number(Protocol.RECEIVE_MAX_MESSAGES, BATCH)
                .number(Protocol.RECEIVE_TIMEOUT_MILLIS, Math.min(timeoutMillis, SLICE_MILLIS));
        return client.connection().send(Protocol.RECEIVE, receive).thenAccept(result -> {
            List<RawdataMessage> messages = Protocol.readMessages(result.message());
            synchronized (buffer) {
                if (generation == asked) {
                    buffer.addAll(messages);
                }
            }
        });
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
                take(TimeUnit.MILLISECONDS.toNanos(SLICE_MILLIS), result); // completes the result itself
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

    @Override
    public void seek(long timestamp) {
        checkOpen();
        turn.lock();
        try {
            synchronized (buffer) {
                generation++;
                buffer.clear();
            }
            client.call(Protocol.SEEK, new ProtoWriter().number(Protocol.HANDLE, handle).number(Protocol.SEEK_TIMESTAMP, timestamp));
        } finally {
            turn.unlock();
        }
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

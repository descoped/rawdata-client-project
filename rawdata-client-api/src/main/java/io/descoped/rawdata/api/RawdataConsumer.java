package io.descoped.rawdata.api;

import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Reads the messages of one topic from a starting point, in the order of the {@link RawdataClient} contract: ids
 * published in increasing order are read in that order. A consumer keeps its own position and is meant for one thread
 * at a time.
 * <p>
 * Reading is pulled by the caller: nothing is delivered until the caller asks, so a caller takes only as much as it
 * can handle. {@link #receive(Duration)} takes one message; {@link #receiveUpTo(int, Duration)} takes a batch of a
 * size the caller chooses.
 */
public interface RawdataConsumer extends AutoCloseable {

    /**
     * Returns the topic this consumer reads.
     *
     * @return the topic
     */
    String topic();

    /**
     * Receives the next message after the current position, waiting up to the timeout for one to be published. On
     * success the position moves to the returned message.
     *
     * @param timeout how long to wait; 0 returns at once
     * @param unit    the unit of the timeout
     * @return the next message, or null if none arrived before the timeout
     * @throws InterruptedException   if the thread is interrupted while waiting
     * @throws RawdataClosedException if the consumer or its client is closed, also while waiting
     */
    @SuppressWarnings("exports") // @Nullable in the signature; JSpecify is not transitive on purpose
    @Nullable RawdataMessage receive(int timeout, TimeUnit unit) throws InterruptedException, RawdataClosedException;

    /**
     * Receives the next message after the current position, waiting up to the timeout for one to be published, as
     * {@link #receive(int, TimeUnit)} does. A timeout longer than {@link Integer#MAX_VALUE} milliseconds (about 24.8
     * days) waits that long.
     *
     * @param timeout how long to wait; zero returns at once
     * @return the next message, or null if none arrived before the timeout
     * @throws NullPointerException     if the timeout is null
     * @throws IllegalArgumentException if the timeout is negative
     * @throws InterruptedException     if the thread is interrupted while waiting
     * @throws RawdataClosedException   if the consumer or its client is closed, also while waiting
     */
    @SuppressWarnings("exports") // @Nullable in the signature; JSpecify is not transitive on purpose
    default @Nullable RawdataMessage receive(Duration timeout) throws InterruptedException, RawdataClosedException {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must not be negative: " + timeout);
        }
        if (timeout.compareTo(Duration.ofNanos(Integer.MAX_VALUE)) <= 0) { // up to about 2.1 seconds: to the nanosecond
            return receive((int) timeout.toNanos(), TimeUnit.NANOSECONDS);
        }
        long millis = timeout.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) > 0 ? Integer.MAX_VALUE : timeout.toMillis();
        return receive((int) millis, TimeUnit.MILLISECONDS);
    }

    /**
     * Receives up to a number of messages: waits up to the timeout for the first, then takes the messages that are
     * available at once, until there are {@code maxMessages}. The position moves to the last message returned. If
     * the consumer is closed, the thread interrupted or a read fails after the first message, the messages received
     * so far are returned (with the interrupt flag set again), so none is lost; the next receive reads again, and fails
     * again if the store still fails.
     *
     * @param maxMessages the most messages to return, 1 or more
     * @param timeout     how long to wait for the first message; zero returns at once
     * @return the messages, in order; empty if none arrived before the timeout
     * @throws NullPointerException     if the timeout is null
     * @throws IllegalArgumentException if maxMessages is less than 1 or the timeout is negative
     * @throws InterruptedException     if the thread is interrupted while waiting
     * @throws RawdataClosedException   if the consumer or its client is closed
     */
    default List<RawdataMessage> receiveUpTo(int maxMessages, Duration timeout) throws InterruptedException, RawdataClosedException {
        if (maxMessages < 1) {
            throw new IllegalArgumentException("maxMessages must be 1 or more: " + maxMessages);
        }
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must not be negative: " + timeout);
        }
        List<RawdataMessage> messages = new ArrayList<>(Math.min(maxMessages, 1024));
        @Nullable RawdataMessage message = receive(timeout);
        while (message != null) {
            messages.add(message);
            message = messages.size() < maxMessages ? receiveAvailable() : null;
        }
        return messages;
    }

    /**
     * The next message if one is available at once, for {@link #receiveUpTo}; null if none is, and also if the
     * consumer is closed, the thread interrupted (the flag set again) or the read fails, so that the messages taken
     * are returned and the next receive reads again.
     */
    private @Nullable RawdataMessage receiveAvailable() {
        try {
            return receive(0, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Receives the next message after the current position when it is available. The position moves to the message
     * before the future completes. At most one receive may be outstanding at a time. A future that is cancelled, times
     * out ({@link CompletableFuture#orTimeout}) or is completed by the caller takes no message: the next receive gets
     * it, and the receive stops waiting. The receive runs on a thread of the client until the future is done. The
     * future may complete while the consumer's turn is held: a dependent that is not async must not wait for another
     * receive of this consumer.
     *
     * @return a future of the next message; it completes exceptionally with {@link RawdataClosedException} if the
     * consumer is closed before a message arrives
     */
    CompletableFuture<RawdataMessage> receiveAsync();

    /**
     * Moves the position so that the next message received is the first one whose id has a time at or after a time.
     *
     * @param timestamp the time in milliseconds since 1970-01-01T00:00Z
     * @throws RawdataClosedException if the consumer or its client is closed
     */
    void seek(long timestamp);

    /**
     * Whether the consumer is closed.
     *
     * @return true after {@link #close()} on the consumer or its client
     */
    boolean isClosed();

    /**
     * Closes the consumer and wakes any receive that waits. Calling it again does nothing.
     */
    @Override
    void close();
}

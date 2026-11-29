package io.descoped.rawdata.bridge;

import io.descoped.rawdata.api.RawdataClosedException;
import io.descoped.rawdata.api.RawdataException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The host's end of the bridge protocol: sends requests on the bridge's input and completes each request's future
 * when its response comes on the bridge's output. A thread of its own reads the responses. When the bridge's output
 * ends (it exited or crashed), every request waiting and every later one fails.
 */
final class BridgeConnection implements AutoCloseable {

    /**
     * How long {@link #close()} waits for the bridge process to exit before it is killed.
     */
    static final long EXIT_SECONDS = 30;

    private final Process process;
    private final OutputStream toBridge;
    private final InputStream fromBridge;
    private final Map<Long, CompletableFuture<Result>> waiting = new ConcurrentHashMap<>();
    private final AtomicLong lastId = new AtomicLong();
    private final AtomicReference<RuntimeException> ended = new AtomicReference<>(); // why no answer can come any more

    /**
     * A connection on a bridge process's standard input and output.
     */
    BridgeConnection(Process process) {
        this(process, process.getOutputStream(), process.getInputStream());
    }

    /**
     * A connection on two streams, and the process they belong to if any (none for a bridge in this process, in tests).
     */
    BridgeConnection(Process process, OutputStream toBridge, InputStream fromBridge) {
        this.process = process;
        this.toBridge = toBridge;
        this.fromBridge = fromBridge;
        Thread reader = new Thread(this::read, "rawdata-bridge-reader");
        reader.setDaemon(true);
        reader.start();
    }

    /**
     * A response's result: the field of the {@code oneof} that answered, and its message.
     */
    record Result(int field, ProtoReader message) {
    }

    /**
     * Sends a request.
     *
     * @param call      the field number of the call in {@code Request}
     * @param arguments the call's message
     * @return its result; failed with the exception the bridge's {@code Error} stands for, or with
     * {@link RawdataException} if the bridge ended
     */
    CompletableFuture<Result> send(int call, ProtoWriter arguments) {
        long id = lastId.incrementAndGet();
        CompletableFuture<Result> result = new CompletableFuture<>();
        waiting.put(id, result);
        byte[] frame = new ProtoWriter().number(Protocol.REQUEST_ID, id).message(call, arguments).toByteArray();
        try {
            synchronized (toBridge) {
                Frames.write(toBridge, frame);
                toBridge.flush();
            }
        } catch (IOException e) {
            end(new RawdataException("The rawdata bridge does not take requests: " + e.getMessage(), e));
        }
        RuntimeException failure = ended.get(); // after the put: a reader that ended meanwhile may have missed this one
        if (failure != null && waiting.remove(id) != null) {
            result.completeExceptionally(failure);
        }
        return result;
    }

    private void read() {
        try {
            Optional<byte[]> frame;
            while ((frame = Frames.read(fromBridge)).isPresent()) {
                answered(new ProtoReader(frame.get()));
            }
            end(new RawdataException("The rawdata bridge ended" + exit()));
        } catch (IOException | RuntimeException e) {
            end(new RawdataException("The rawdata bridge's answers broke off" + exit() + ": " + e.getMessage(), e));
        }
    }

    private void answered(ProtoReader response) {
        long id = 0;
        Result result = null;
        RuntimeException failure = null;
        while (response.next()) {
            if (response.field() == Protocol.RESPONSE_ID) {
                id = response.number();
            } else if (response.field() == Protocol.ERROR) {
                failure = Protocol.exception(response.message());
            } else if (response.field() >= Protocol.OK && response.field() <= Protocol.OPENED) { // ERROR is taken above
                result = new Result(response.field(), response.message());
            } else {
                response.skip();
            }
        }
        CompletableFuture<Result> waiter = waiting.remove(id);
        if (waiter == null) {
            throw new ProtocolException("The rawdata bridge answered request " + id + ", which waits for no answer");
        }
        if (failure != null) {
            waiter.completeExceptionally(failure);
        } else if (result != null) {
            waiter.complete(result);
        } else {
            waiter.completeExceptionally(new ProtocolException("The rawdata bridge's answer to request " + id + " has no result"));
        }
    }

    private String exit() {
        if (process == null) {
            return "";
        }
        try {
            if (process.waitFor(1, TimeUnit.SECONDS)) {
                return " (exit status " + process.exitValue() + ")";
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return "";
    }

    private void end(RuntimeException failure) {
        ended.compareAndSet(null, failure);
        RuntimeException first = ended.get();
        for (Long id : waiting.keySet()) {
            CompletableFuture<Result> waiter = waiting.remove(id);
            if (waiter != null) {
                waiter.completeExceptionally(first);
            }
        }
    }

    /**
     * Whether the bridge can still answer.
     */
    boolean isOpen() {
        return ended.get() == null;
    }

    /**
     * Ends the bridge's input, so that it closes its client and exits, and waits at most {@link #EXIT_SECONDS} for it
     * to exit; then kills it. Requests still waiting fail.
     */
    @Override
    public void close() {
        try {
            toBridge.close();
        } catch (IOException e) {
            // the bridge is gone already
        }
        if (process != null) {
            try {
                if (!process.waitFor(EXIT_SECONDS, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            } catch (InterruptedException e) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
        end(new RawdataClosedException("The rawdata bridge is closed"));
    }
}

package io.descoped.rawdata.bridge;

import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.api.RawdataClosedException;
import io.descoped.rawdata.api.RawdataConsumer;
import io.descoped.rawdata.api.RawdataCursor;
import io.descoped.rawdata.api.RawdataMessage;
import io.descoped.rawdata.api.RawdataMetadataClient;
import io.descoped.rawdata.api.RawdataProducer;
import io.descoped.rawdata.provider.avro.AvroRawdataClient;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The rawdata bridge: a process that runs one rawdata client for a host in another language, which talks to it with
 * the protocol of {@code rawdata_bridge.proto} on the process's standard input and output. See that file for the
 * protocol; {@link #main} for the process.
 * <p>
 * Each request runs on a thread of the bridge's own, so a receive that waits holds up no other request. The publishes,
 * receives and seeks of one handle run one at a time in the order they came, which keeps a producer's messages in the
 * order the host sent them; closing a producer waits behind its publishes, closing a consumer runs at once and wakes
 * its receive. {@code Close} waits for the requests that write (all but receives) before it closes the client.
 */
public final class RawdataBridge {

    /**
     * The most a receive puts in one answer; a single message may be larger, and is then answered alone.
     */
    static final int MAX_RECEIVE_BYTES = 16 * 1024 * 1024;

    /**
     * How long {@code Close} waits for the requests that write before it closes the client.
     */
    static final Duration CLOSE_WAIT = Duration.ofMinutes(1);

    private static final System.Logger LOG = System.getLogger(RawdataBridge.class.getName());

    private final InputStream in;
    private final OutputStream out;
    private final ExecutorService threads;
    private final Map<Long, Object> handles = new ConcurrentHashMap<>();
    private final Map<Long, Serial> serials = new ConcurrentHashMap<>();
    private final AtomicLong lastHandle = new AtomicLong();
    private final AtomicReference<RawdataClient> client = new AtomicReference<>();
    private final Object writing = new Object();
    private int writes; // guarded by writing: requests that write, running or queued

    RawdataBridge(InputStream in, OutputStream out) {
        this.in = in;
        this.out = out;
        AtomicInteger count = new AtomicInteger();
        this.threads = Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task, "rawdata-bridge-" + count.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Runs the bridge on this process's standard input and output, until the host sends {@code Close} or its input
     * ends. Standard output carries the protocol only: whatever else writes to {@code System.out} goes to standard
     * error, where the bridge's libraries log.
     *
     * @param arguments none
     */
    public static void main(String[] arguments) {
        OutputStream protocol = new BufferedOutputStream(new FileOutputStream(FileDescriptor.out), 64 * 1024);
        System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8));
        int status = new RawdataBridge(new BufferedInputStream(System.in, 64 * 1024), protocol).serve();
        System.exit(status);
    }

    /**
     * Serves requests until {@code Close} or the end of the input, then closes the client.
     *
     * @return the process's exit status: 0, or 1 if the input broke the protocol, the host could not be answered, or
     * closing the client failed
     */
    int serve() {
        int status = read();
        return shutDown(status);
    }

    private int read() {
        try {
            Optional<byte[]> frame;
            while ((frame = Frames.read(in)).isPresent()) {
                if (!dispatch(frame.get())) {
                    return 0;
                }
            }
            return 0; // the host's end of the pipe closed: it exited, or let go of the bridge
        } catch (IOException | UncheckedIOException | ProtocolException e) {
            LOG.log(System.Logger.Level.ERROR, "rawdata-bridge stops: " + e.getMessage());
            return 1;
        }
    }

    private int shutDown(int status) {
        try {
            closeClient();
            return status;
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "rawdata-bridge: closing the client failed: " + e.getMessage());
            return 1;
        } finally {
            threads.shutdownNow();
        }
    }

    /**
     * Runs or queues one request.
     *
     * @return false after {@code Close}
     */
    private boolean dispatch(byte[] frame) {
        ProtoReader request = new ProtoReader(frame);
        long id = 0;
        int call = 0;
        ProtoReader arguments = null;
        while (request.next()) {
            if (request.field() == Protocol.REQUEST_ID) {
                id = request.number();
            } else if (request.field() >= Protocol.OPEN && request.field() <= Protocol.METADATA_REMOVE) {
                call = request.field();
                arguments = request.message();
            } else {
                request.skip();
            }
        }
        if (arguments == null) {
            throw new ProtocolException("Request " + id + " has no call this bridge knows");
        }
        long requestId = id;
        ProtoReader args = arguments;
        int requested = call;
        switch (requested) {
            case Protocol.OPEN:
                answer(requestId, () -> open(args)); // before any other request: the client exists after it
                return true;
            case Protocol.CLOSE:
                awaitWrites();
                answer(requestId, () -> {
                    closeClient();
                    return ok();
                });
                return false;
            case Protocol.PUBLISH, Protocol.RECEIVE, Protocol.SEEK:
                inOrder(requestId, requested, args);
                return true;
            case Protocol.CLOSE_HANDLE:
                if (handles.get(handleOf(args)) instanceof RawdataProducer) {
                    inOrder(requestId, requested, args); // after the publishes sent before it, asynchronous ones too
                } else {
                    threads.execute(task(requestId, requested, args)); // wakes a receive that waits
                }
                return true;
            default:
                threads.execute(task(requestId, requested, args));
                return true;
        }
    }

    /**
     * A request as a task that answers it, counted among the writes unless it is a receive.
     */
    private Runnable task(long requestId, int call, ProtoReader arguments) {
        if (call == Protocol.RECEIVE) {
            return () -> answer(requestId, () -> call(call, arguments));
        }
        synchronized (writing) {
            writes++;
        }
        return () -> {
            try {
                answer(requestId, () -> call(call, arguments));
            } finally {
                synchronized (writing) {
                    writes--;
                    writing.notifyAll();
                }
            }
        };
    }

    /**
     * Waits, at most {@link #CLOSE_WAIT}, until the requests that write are answered: a host that sends {@code Close}
     * after a publish without waiting for its answer still gets the publish.
     */
    private void awaitWrites() {
        long deadline = System.nanoTime() + CLOSE_WAIT.toNanos();
        synchronized (writing) {
            try {
                for (long left = CLOSE_WAIT.toNanos(); writes > 0 && left > 0; left = deadline - System.nanoTime()) {
                    TimeUnit.NANOSECONDS.timedWait(writing, left);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Queues a request of a handle behind the handle's earlier ones.
     */
    private void inOrder(long requestId, int call, ProtoReader arguments) {
        long handle = handleOf(arguments);
        Serial serial = serials.get(handle);
        if (serial == null) {
            answer(requestId, () -> {
                throw new Protocol.NoSuchHandleException(handle);
            });
            return;
        }
        serial.execute(task(requestId, call, arguments));
    }

    private static long handleOf(ProtoReader arguments) {
        ProtoReader copy = arguments.copy();
        while (copy.next()) {
            if (copy.field() == Protocol.HANDLE) {
                return copy.number();
            }
            copy.skip();
        }
        return 0;
    }

    private ProtoWriter call(int call, ProtoReader arguments) throws InterruptedException {
        switch (call) {
            case Protocol.OPEN_PRODUCER:
                return handle(client().producer(Fields.of(arguments).string(Protocol.TOPIC)), true);
            case Protocol.PUBLISH:
                return publish(arguments);
            case Protocol.OPEN_CURSOR:
                return handle(cursor(Fields.of(arguments)), false);
            case Protocol.OPEN_CONSUMER:
                return consumer(Fields.of(arguments));
            case Protocol.RECEIVE:
                return receive(Fields.of(arguments));
            case Protocol.SEEK:
                return seek(Fields.of(arguments));
            case Protocol.CLOSE_HANDLE:
                return closeHandle(Fields.of(arguments).number(Protocol.HANDLE));
            case Protocol.LAST_MESSAGE:
                return lastMessage(Fields.of(arguments).string(Protocol.TOPIC));
            case Protocol.FLUSH:
                return flush(Fields.of(arguments).string(Protocol.TOPIC));
            default:
                return metadata(call, Fields.of(arguments));
        }
    }

    private ProtoWriter open(ProtoReader arguments) {
        Map<String, String> configuration = new LinkedHashMap<>();
        while (arguments.next()) {
            if (arguments.field() == Protocol.CONFIGURATION) {
                Fields entry = Fields.of(arguments.message());
                configuration.put(entry.stringOr(Protocol.MAP_KEY, ""), entry.stringOr(Protocol.MAP_VALUE, ""));
            } else {
                arguments.skip();
            }
        }
        if (client.get() != null) {
            throw new IllegalStateException("The bridge's client is open already");
        }
        client.set(RawdataClient.create(configuration));
        return ok();
    }

    private ProtoWriter publish(ProtoReader arguments) {
        long handle = 0;
        List<RawdataMessage> messages = new ArrayList<>();
        while (arguments.next()) {
            if (arguments.field() == Protocol.HANDLE) {
                handle = arguments.number();
            } else if (arguments.field() == Protocol.PUBLISH_MESSAGES) {
                messages.add(Protocol.message(arguments.message()));
            } else {
                arguments.skip();
            }
        }
        handle(handle, RawdataProducer.class).publish(messages.toArray(new RawdataMessage[0]));
        return ok();
    }

    private RawdataCursor cursor(Fields fields) {
        String topic = fields.string(Protocol.TOPIC);
        byte[] id = fields.bytes(Protocol.CURSOR_ID);
        boolean inclusive = fields.number(Protocol.CURSOR_INCLUSIVE) != 0;
        if (id != null && id.length > 0) {
            return client().cursorOf(topic, Protocol.id(id), inclusive);
        }
        return client().cursorOf(topic, fields.string(Protocol.CURSOR_POSITION), inclusive,
                fields.number(Protocol.CURSOR_APPROX_TIMESTAMP), Duration.ofSeconds(fields.number(Protocol.CURSOR_TOLERANCE_SECONDS),
                        (int) fields.number(Protocol.CURSOR_TOLERANCE_NANOS)));
    }

    private ProtoWriter consumer(Fields fields) {
        long cursor = fields.number(Protocol.CONSUMER_CURSOR);
        RawdataConsumer consumer = client().consumer(fields.string(Protocol.TOPIC),
                cursor == 0 ? null : handle(cursor, RawdataCursor.class));
        return handle(new Reading(consumer), true);
    }

    /**
     * Answers the message held back by the last receive, or waits for one; then takes the messages already there,
     * up to the count asked for and {@link #MAX_RECEIVE_BYTES}. A message that would carry the answer past that is held
     * back for the next receive, so an answer is never larger than its first message or that limit.
     */
    private ProtoWriter receive(Fields fields) throws InterruptedException {
        Reading reading = handle(fields.number(Protocol.HANDLE), Reading.class);
        long max = Math.max(1, fields.number(Protocol.RECEIVE_MAX_MESSAGES));
        long timeout = Math.min(Integer.MAX_VALUE, Math.max(0, fields.number(Protocol.RECEIVE_TIMEOUT_MILLIS)));
        RawdataMessage message = reading.held != null ? reading.held : reading.consumer.receive((int) timeout, TimeUnit.MILLISECONDS);
        reading.held = null;
        ProtoWriter messages = new ProtoWriter();
        long count = 0;
        long bytes = 0;
        while (message != null) {
            messages.message(Protocol.MESSAGES, Protocol.message(message));
            count++;
            bytes += size(message);
            message = count < max ? next(reading.consumer) : null;
            if (message != null && bytes + size(message) > MAX_RECEIVE_BYTES) {
                reading.held = message;
                message = null;
            }
        }
        return new ProtoWriter().message(Protocol.MESSAGES_RESULT, messages);
    }

    private static RawdataMessage next(RawdataConsumer consumer) throws InterruptedException {
        try {
            return consumer.receive(0, TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            return null; // closed, or a failed read: the messages taken are answered; the next receive reads again
        }
    }

    private static long size(RawdataMessage message) {
        long bytes = 0;
        for (String key : message.keys()) {
            bytes += message.length(key);
        }
        return bytes;
    }

    private ProtoWriter seek(Fields fields) {
        Reading reading = handle(fields.number(Protocol.HANDLE), Reading.class);
        reading.held = null; // read before the seek, as a consumer's read-ahead
        reading.consumer.seek(fields.number(Protocol.SEEK_TIMESTAMP));
        return ok();
    }

    private ProtoWriter lastMessage(String topic) {
        RawdataMessage last = client().lastMessage(topic);
        ProtoWriter messages = new ProtoWriter();
        if (last != null) {
            messages.message(Protocol.MESSAGES, Protocol.message(last));
        }
        return new ProtoWriter().message(Protocol.MESSAGES_RESULT, messages);
    }

    private ProtoWriter flush(String topic) {
        if (client() instanceof AvroRawdataClient avro) {
            avro.flush(topic);
        }
        return ok();
    }

    private ProtoWriter metadata(int call, Fields fields) {
        RawdataMetadataClient metadata = client().metadata(fields.string(Protocol.TOPIC));
        switch (call) {
            case Protocol.METADATA_KEYS: {
                ProtoWriter keys = new ProtoWriter();
                for (String key : metadata.keys()) {
                    keys.string(Protocol.KEYS, key);
                }
                return new ProtoWriter().message(Protocol.KEYS_RESULT, keys);
            }
            case Protocol.METADATA_GET:
                return new ProtoWriter().message(Protocol.VALUE_RESULT,
                        new ProtoWriter().bytes(Protocol.VALUE, metadata.get(fields.string(Protocol.METADATA_KEY))));
            case Protocol.METADATA_PUT:
                metadata.put(fields.string(Protocol.METADATA_KEY), fields.bytes(Protocol.METADATA_VALUE));
                return ok();
            case Protocol.METADATA_REMOVE:
                metadata.remove(fields.string(Protocol.METADATA_KEY));
                return ok();
            default:
                throw new ProtocolException("Unknown call " + call);
        }
    }

    private ProtoWriter handle(Object opened, boolean ordered) {
        long handle = lastHandle.incrementAndGet();
        handles.put(handle, opened);
        if (ordered) {
            serials.put(handle, new Serial());
        }
        return new ProtoWriter().message(Protocol.HANDLE_RESULT, new ProtoWriter().number(Protocol.HANDLE, handle));
    }

    private <T> T handle(long handle, Class<T> type) {
        Object opened = handles.get(handle);
        if (!type.isInstance(opened)) {
            throw new Protocol.NoSuchHandleException(handle);
        }
        return type.cast(opened);
    }

    private ProtoWriter closeHandle(long handle) {
        Object opened = handles.remove(handle);
        serials.remove(handle);
        if (opened instanceof RawdataProducer producer) {
            producer.close();
        } else if (opened instanceof Reading reading) {
            reading.consumer.close();
        }
        return ok();
    }

    private RawdataClient client() {
        RawdataClient open = client.get();
        if (open == null) {
            throw new IllegalStateException("The bridge's client is not open: the first request must be Open");
        }
        return open;
    }

    private void closeClient() {
        RawdataClient open = client.getAndSet(null);
        if (open != null) {
            open.close();
        }
    }

    private static ProtoWriter ok() {
        return new ProtoWriter().message(Protocol.OK, new ProtoWriter());
    }

    /**
     * Runs a call and writes its answer, or its failure as an {@code Error}. Every request is answered: a malformed
     * call's fields too ({@code INVALID_ARGUMENT}), and an {@code Error}, which is then rethrown.
     */
    private void answer(long requestId, Call call) {
        byte[] result;
        try {
            result = call.run().toByteArray();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // the bridge is closing
            result = failure(new RawdataClosedException("The rawdata bridge is closing"));
        } catch (RuntimeException e) {
            result = failure(e);
        } catch (Error e) { // NOSONAR: answered, so that the host does not wait for ever, then rethrown
            write(requestId, failure(e));
            throw e;
        }
        write(requestId, result);
    }

    private static byte[] failure(Throwable failure) {
        return new ProtoWriter().message(Protocol.ERROR, Protocol.errorOf(failure)).toByteArray();
    }

    private void write(long requestId, byte[] result) {
        byte[] id = new ProtoWriter().number(Protocol.RESPONSE_ID, requestId).toByteArray();
        byte[] response = new byte[id.length + result.length];
        System.arraycopy(id, 0, response, 0, id.length);
        System.arraycopy(result, 0, response, id.length, result.length);
        synchronized (out) {
            try {
                Frames.write(out, response);
                out.flush();
            } catch (IOException e) {
                throw new UncheckedIOException("Writing to the host failed", e); // the host is gone
            }
        }
    }

    /**
     * A call that answers with a {@code Response}'s result field.
     */
    @FunctionalInterface
    private interface Call {
        ProtoWriter run() throws InterruptedException;
    }

    /**
     * A consumer, and the message its last receive held back. Only the handle's receives and seeks, one at a time,
     * touch the held message.
     */
    private static final class Reading {

        final RawdataConsumer consumer;
        RawdataMessage held;

        Reading(RawdataConsumer consumer) {
            this.consumer = consumer;
        }
    }

    /**
     * Runs one handle's tasks one at a time, in order, on the bridge's threads. Each task runs on a task of its own,
     * so a task that fails, even with an {@code Error}, holds up none after it.
     */
    private final class Serial {

        private final Queue<Runnable> tasks = new ArrayDeque<>();
        private boolean running; // guarded by tasks

        void execute(Runnable task) {
            synchronized (tasks) {
                tasks.add(task);
                if (running) {
                    return;
                }
                running = true;
            }
            schedule();
        }

        private void schedule() {
            try {
                threads.execute(this::runNext);
            } catch (RejectedExecutionException e) {
                // the bridge is shutting down: the tasks left are not answered, as the host is gone or closed it
            }
        }

        private void runNext() {
            Runnable task;
            synchronized (tasks) {
                task = tasks.poll();
                if (task == null) {
                    running = false;
                    return;
                }
            }
            try {
                task.run();
            } finally {
                schedule();
            }
        }
    }

    /**
     * The fields of a call's message by number, read at once (a call has a few small fields).
     */
    private static final class Fields {

        private final Map<Integer, Object> values = new HashMap<>();

        static Fields of(ProtoReader reader) {
            Fields fields = new Fields();
            while (reader.next()) {
                fields.values.put(reader.field(), reader.raw());
            }
            return fields;
        }

        long number(int field) {
            Object value = values.get(field);
            return value instanceof Long number ? number : 0;
        }

        String string(int field) {
            byte[] value = bytes(field);
            return value == null ? null : new String(value, StandardCharsets.UTF_8);
        }

        String stringOr(int field, String absent) {
            String value = string(field);
            return value == null ? absent : value;
        }

        byte[] bytes(int field) {
            Object value = values.get(field);
            return value instanceof byte[] bytes ? bytes : null;
        }
    }
}

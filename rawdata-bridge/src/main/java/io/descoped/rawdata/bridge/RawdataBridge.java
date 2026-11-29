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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The rawdata bridge: a process that runs one rawdata client for a host in another language, which talks to it with
 * the protocol of {@code rawdata_bridge.proto} on the process's standard input and output. See that file for the
 * protocol; {@link #main} for the process.
 * <p>
 * Each request runs on a thread of the bridge's own, so a receive that waits holds up no other request. The publishes,
 * receives and seeks of one handle run one at a time in the order they came, which keeps a producer's messages in the
 * order the host sent them; closing a handle runs at once, so closing a consumer wakes its receive.
 */
public final class RawdataBridge {

    /**
     * The most a receive puts in one answer, besides its first message (a single message may be larger).
     */
    static final int MAX_RECEIVE_BYTES = 16 * 1024 * 1024;

    private final InputStream in;
    private final OutputStream out;
    private final ExecutorService threads;
    private final Map<Long, Object> handles = new ConcurrentHashMap<>();
    private final Map<Long, Serial> serials = new ConcurrentHashMap<>();
    private final AtomicLong lastHandle = new AtomicLong();
    private volatile RawdataClient client;

    RawdataBridge(InputStream in, OutputStream out) {
        this.in = in;
        this.out = out;
        AtomicInteger count = new AtomicInteger();
        ThreadFactory factory = task -> {
            Thread thread = new Thread(task, "rawdata-bridge-" + count.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        this.threads = Executors.newCachedThreadPool(factory);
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
     * @return the process's exit status: 0, or 1 if the input broke the protocol or failed
     */
    int serve() {
        try {
            for (byte[] frame; (frame = Frames.read(in)) != null; ) {
                if (!dispatch(frame)) {
                    return 0;
                }
            }
            return 0; // the host's end of the pipe closed: it exited, or let go of the bridge
        } catch (IOException | ProtocolException e) {
            System.err.println("rawdata-bridge: " + e.getMessage());
            return 1;
        } finally {
            closeClient();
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
                answer(requestId, () -> {
                    closeClient();
                    return ok();
                });
                return false;
            case Protocol.PUBLISH:
            case Protocol.RECEIVE:
            case Protocol.SEEK:
                inOrder(requestId, requested, args);
                return true;
            case Protocol.CLOSE_HANDLE:
                if (handles.get(handleOf(args)) instanceof RawdataProducer) {
                    inOrder(requestId, requested, args); // after the publishes sent before it, asynchronous ones too
                } else {
                    threads.execute(() -> answer(requestId, () -> call(requested, args))); // wakes a receive that waits
                }
                return true;
            default:
                threads.execute(() -> answer(requestId, () -> call(requested, args)));
                return true;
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
        serial.execute(() -> answer(requestId, () -> call(call, arguments)));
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
            case Protocol.SEEK: {
                Fields fields = Fields.of(arguments);
                handle(fields.number(Protocol.HANDLE), RawdataConsumer.class).seek(fields.number(Protocol.SEEK_TIMESTAMP));
                return ok();
            }
            case Protocol.CLOSE_HANDLE:
                return closeHandle(Fields.of(arguments).number(Protocol.HANDLE));
            case Protocol.LAST_MESSAGE: {
                RawdataMessage last = client().lastMessage(Fields.of(arguments).string(Protocol.TOPIC));
                ProtoWriter messages = new ProtoWriter();
                if (last != null) {
                    messages.message(Protocol.MESSAGES, Protocol.message(last));
                }
                return new ProtoWriter().message(Protocol.MESSAGES_RESULT, messages);
            }
            case Protocol.FLUSH:
                return flush(Fields.of(arguments).string(Protocol.TOPIC));
            default:
                return metadata(call, Fields.of(arguments));
        }
    }

    private ProtoWriter open(ProtoReader arguments) {
        if (client != null) {
            throw new IllegalStateException("The bridge's client is open already");
        }
        Map<String, String> configuration = new LinkedHashMap<>();
        while (arguments.next()) {
            if (arguments.field() == Protocol.CONFIGURATION) {
                Fields entry = Fields.of(arguments.message());
                configuration.put(entry.stringOr(Protocol.MAP_KEY, ""), entry.stringOr(Protocol.MAP_VALUE, ""));
            } else {
                arguments.skip();
            }
        }
        client = RawdataClient.create(configuration);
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
        return handle(consumer, true);
    }

    private ProtoWriter receive(Fields fields) throws InterruptedException {
        RawdataConsumer consumer = handle(fields.number(Protocol.HANDLE), RawdataConsumer.class);
        long max = Math.max(1, fields.number(Protocol.RECEIVE_MAX_MESSAGES));
        long timeout = Math.min(Integer.MAX_VALUE, Math.max(0, fields.number(Protocol.RECEIVE_TIMEOUT_MILLIS)));
        ProtoWriter messages = new ProtoWriter();
        RawdataMessage message = consumer.receive((int) timeout, TimeUnit.MILLISECONDS);
        long count = 0;
        long bytes = 0;
        while (message != null) {
            messages.message(Protocol.MESSAGES, Protocol.message(message));
            count++;
            for (String key : message.keys()) {
                bytes += message.length(key);
            }
            if (count >= max || bytes >= MAX_RECEIVE_BYTES) {
                break;
            }
            try {
                message = consumer.receive(0, TimeUnit.MILLISECONDS);
            } catch (RuntimeException e) {
                break; // closed, or a failed read: the messages taken are answered; the next receive reads again
            }
        }
        return new ProtoWriter().message(Protocol.MESSAGES_RESULT, messages);
    }

    private ProtoWriter flush(String topic) {
        RawdataClient open = client();
        if (open instanceof AvroRawdataClient avro) {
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
        if (opened instanceof AutoCloseable) {
            try {
                ((AutoCloseable) opened).close();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("Closing handle " + handle + " failed: " + e.getMessage(), e);
            }
        }
        return ok();
    }

    private RawdataClient client() {
        RawdataClient open = client;
        if (open == null) {
            throw new IllegalStateException("The bridge's client is not open: the first request must be Open");
        }
        return open;
    }

    private void closeClient() {
        RawdataClient open = client;
        if (open != null) {
            open.close();
        }
    }

    private static ProtoWriter ok() {
        return new ProtoWriter().message(Protocol.OK, new ProtoWriter());
    }

    /**
     * Runs a call and writes its answer, or its failure as an {@code Error}.
     */
    private void answer(long requestId, Call call) {
        byte[] result;
        try {
            result = call.run().toByteArray();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // the bridge is closing
            result = failure(new RawdataClosedException("The rawdata bridge is closing"));
        } catch (ProtocolException e) {
            throw e;
        } catch (RuntimeException e) {
            result = failure(e);
        } catch (Error e) { // NOSONAR: answered, so that the host does not wait for ever, then rethrown
            write(concat(new ProtoWriter().number(Protocol.RESPONSE_ID, requestId).toByteArray(), failure(e)));
            throw e;
        }
        write(concat(new ProtoWriter().number(Protocol.RESPONSE_ID, requestId).toByteArray(), result));
    }

    private static byte[] failure(Throwable failure) {
        return new ProtoWriter().message(Protocol.ERROR, Protocol.error(failure)).toByteArray();
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] both = new byte[first.length + second.length];
        System.arraycopy(first, 0, both, 0, first.length);
        System.arraycopy(second, 0, both, first.length, second.length);
        return both;
    }

    private void write(byte[] response) {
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
     * Runs one handle's tasks one at a time, in order, on the bridge's threads.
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
            threads.execute(this::drain);
        }

        private void drain() {
            for (; ; ) {
                Runnable task;
                synchronized (tasks) {
                    task = tasks.poll();
                    if (task == null) {
                        running = false;
                        return;
                    }
                }
                task.run();
            }
        }
    }

    /**
     * The fields of a call's message by number, read at once (a call has a few small fields).
     */
    private static final class Fields {

        private final Map<Integer, Object> values = new java.util.HashMap<>();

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

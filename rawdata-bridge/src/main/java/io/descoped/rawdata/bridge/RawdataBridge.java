package io.descoped.rawdata.bridge;

import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.api.RawdataClientInitializer;
import io.descoped.rawdata.api.RawdataClosedException;
import io.descoped.rawdata.api.RawdataConsumer;
import io.descoped.rawdata.api.RawdataCursor;
import io.descoped.rawdata.api.RawdataMessage;
import io.descoped.rawdata.api.RawdataMetadataClient;
import io.descoped.rawdata.api.RawdataProducer;
import io.descoped.rawdata.provider.avro.AvroRawdataClient;
import io.descoped.service.provider.api.ProviderName;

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
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.ServiceLoader;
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

    /**
     * The protocol version this bridge speaks (rawdata_bridge.proto).
     */
    static final int PROTOCOL_VERSION = 1;

    private static final String BRIDGE_PROVIDER = "bridge";

    /**
     * How long a receive waits in its consumer at a time, between its checks for a seek that overtook it: a seek waits
     * at most that long for a receive that waits.
     */
    static final long WAIT_SLICE_MILLIS = 250;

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
     * @param arguments none to serve the protocol; or a command and its options: {@code build-runtime} (see
     *                  {@code build-runtime --help}), or {@code check-tls}, which {@code build-runtime} runs on a
     *                  runtime whose providers need TLS
     */
    public static void main(String[] arguments) {
        if (arguments.length > 0) {
            PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
            PrintStream err = new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8);
            List<String> command = List.of(arguments);
            System.exit(command(command.get(0), command.subList(1, command.size()), out, err));
        }
        OutputStream protocol = new BufferedOutputStream(new FileOutputStream(FileDescriptor.out), 64 * 1024);
        System.setOut(new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8));
        int status = new RawdataBridge(new BufferedInputStream(System.in, 64 * 1024), protocol).serve();
        System.exit(status);
    }

    /**
     * Runs a command of the bridge's jar.
     *
     * @return its exit status; 2 for a command it does not know
     */
    static int command(String name, List<String> options, PrintStream out, PrintStream err) {
        switch (name) {
            case "build-runtime":
                return RuntimeBuilder.run(options, out, err);
            case "check-tls":
                return RuntimeBuilder.checkTls(out, err);
            default:
                err.println("Unknown command: " + name + ". Without arguments the bridge serves the protocol on its"
                        + " standard input and output; the command is build-runtime (--help).");
                return 2;
        }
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
            case Protocol.PUBLISH:
                inOrder(requestId, requested, args);
                return true;
            case Protocol.RECEIVE:
                receiveInOrder(requestId, args);
                return true;
            case Protocol.SEEK:
                seekInOrder(requestId, args);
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
        return task(requestId, () -> call(call, arguments), call == Protocol.RECEIVE);
    }

    private Runnable task(long requestId, Call call, boolean receive) {
        if (receive) {
            return () -> answer(requestId, call);
        }
        synchronized (writing) {
            writes++;
        }
        return () -> {
            try {
                answer(requestId, call);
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
     * Queues a receive, noting the seeks sent before it: one sent after it overtakes it.
     */
    private void receiveInOrder(long requestId, ProtoReader arguments) {
        Object opened = handles.get(handleOf(arguments));
        if (!(opened instanceof Reading reading)) {
            inOrder(requestId, Protocol.RECEIVE, arguments); // answered: no such consumer
            return;
        }
        long seeks = reading.seeks.get();
        inOrder(requestId, () -> receive(Fields.of(arguments), seeks), handleOf(arguments), true);
    }

    /**
     * Queues a seek behind the handle's receives, counting it as it comes: a receive queued before it, or waiting, sees
     * the count change and is answered empty, within {@link #WAIT_SLICE_MILLIS}. Only the queued seek moves the
     * consumer, in the handle's order.
     */
    private void seekInOrder(long requestId, ProtoReader arguments) {
        Object opened = handles.get(handleOf(arguments));
        if (opened instanceof Reading reading) {
            reading.seeks.incrementAndGet();
        }
        inOrder(requestId, Protocol.SEEK, arguments);
    }

    /**
     * Queues a request of a handle behind the handle's earlier ones.
     */
    private void inOrder(long requestId, int call, ProtoReader arguments) {
        inOrder(requestId, () -> call(call, arguments), handleOf(arguments), call == Protocol.RECEIVE);
    }

    private void inOrder(long requestId, Call call, long handle, boolean receive) {
        Serial serial = serials.get(handle);
        if (serial == null) {
            answer(requestId, () -> {
                throw new Protocol.NoSuchHandleException(handle);
            });
            return;
        }
        serial.execute(task(requestId, call, receive));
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

    private ProtoWriter call(int call, ProtoReader arguments) {
        switch (call) {
            case Protocol.OPEN_PRODUCER:
                return handle(client().producer(Fields.of(arguments).string(Protocol.TOPIC)), true);
            case Protocol.PUBLISH:
                return publish(arguments);
            case Protocol.OPEN_CURSOR:
                return handle(cursor(Fields.of(arguments)), false);
            case Protocol.OPEN_CONSUMER:
                return consumer(Fields.of(arguments));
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
        long version = 1;
        while (arguments.next()) {
            if (arguments.field() == Protocol.CONFIGURATION) {
                Fields entry = Fields.of(arguments.message());
                configuration.put(entry.stringOr(Protocol.MAP_KEY, ""), entry.stringOr(Protocol.MAP_VALUE, ""));
            } else if (arguments.field() == Protocol.OPEN_PROTOCOL_VERSION) {
                version = arguments.number();
            } else {
                arguments.skip();
            }
        }
        if (version != PROTOCOL_VERSION) {
            throw new UnsupportedOperationException("The host speaks protocol " + version + "; this bridge ("
                    + bridgeVersion() + ") speaks protocol " + PROTOCOL_VERSION);
        }
        if (client.get() != null) {
            throw new IllegalStateException("The bridge's client is open already");
        }
        List<String> providers = providers();
        String provider = configuration.get(RawdataClient.PROVIDER_KEY);
        if (provider != null && !providers.contains(provider)) {
            throw new IllegalArgumentException("This bridge has no provider '" + provider + "'; it has " + providers);
        }
        client.set(RawdataClient.create(configuration));
        ProtoWriter opened = new ProtoWriter().number(Protocol.OPENED_PROTOCOL_VERSION, PROTOCOL_VERSION)
                .string(Protocol.OPENED_BRIDGE_VERSION, bridgeVersion());
        providers.forEach(name -> opened.string(Protocol.OPENED_PROVIDERS, name));
        return new ProtoWriter().message(Protocol.OPENED, opened);
    }

    /**
     * The providers on this bridge's class path or module path, by name, without starting any.
     */
    static List<String> providers() {
        return ServiceLoader.load(RawdataClientInitializer.class).stream()
                .map(provider -> provider.type().getAnnotation(ProviderName.class))
                .filter(Objects::nonNull).map(ProviderName::value)
                .filter(name -> !BRIDGE_PROVIDER.equals(name)) // a bridge in a bridge is no use
                .sorted().toList();
    }

    /**
     * This bridge's version, from its jar's manifest; "development" when it runs from classes.
     */
    static String bridgeVersion() {
        String version = RawdataBridge.class.getPackage().getImplementationVersion();
        return version == null ? "development" : version;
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
     * Answers the messages read and not acknowledged, then waits for more: up to the count asked for and
     * {@link #MAX_RECEIVE_BYTES}, as a batch of its own. The host acknowledges the last batch it delivered with the next
     * receive, which drops those messages; a batch it did not acknowledge stays at the front, and the next receive
     * answers it again, cut to that receive's count, under a new number. A message that would carry an answer past the
     * limit waits for the next receive, so an answer is never larger than its first message or that limit. A receive
     * that a later seek overtook is answered empty: the seek drops what was read and reads from its position.
     *
     * @param seeks the seeks sent before this receive
     */
    private ProtoWriter receive(Fields fields, long seeks) throws InterruptedException {
        Reading reading = handle(fields.number(Protocol.HANDLE), Reading.class);
        if (fields.number(Protocol.RECEIVE_ACK) == reading.batch) {
            for (int i = 0; i < reading.answered; i++) {
                reading.pending.removeFirst(); // delivered
            }
        }
        reading.answered = 0;
        long max = Math.max(1, fields.number(Protocol.RECEIVE_MAX_MESSAGES));
        long timeout = Math.min(Integer.MAX_VALUE, Math.max(0, fields.number(Protocol.RECEIVE_TIMEOUT_MILLIS)));
        awaitFirst(reading, seeks, timeout);
        if (reading.seeks.get() != seeks) {
            return batch(List.of(), 0); // overtaken by a seek, which drops what was read
        }
        List<RawdataMessage> taken = take(reading, max);
        if (taken.isEmpty()) {
            return batch(List.of(), 0); // none came in time
        }
        reading.answered = taken.size();
        reading.batch++;
        return batch(taken, reading.batch);
    }

    /**
     * Waits until a message is pending, the time is up, or a seek sent after the receive is seen, in slices so that
     * the seek is seen within one.
     */
    private static void awaitFirst(Reading reading, long seeks, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        for (boolean first = true; reading.pending.isEmpty() && reading.seeks.get() == seeks; first = false) {
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (!first && remaining <= 0) {
                return;
            }
            RawdataMessage message = reading.consumer.receive((int) Math.min(Math.max(0, remaining), WAIT_SLICE_MILLIS),
                    TimeUnit.MILLISECONDS);
            if (message != null) {
                reading.pending.addLast(message);
            }
        }
    }

    /**
     * The pending messages, then those already there, up to the count and {@link #MAX_RECEIVE_BYTES}; one past the
     * limit stays pending for the next receive.
     */
    private static List<RawdataMessage> take(Reading reading, long max) throws InterruptedException {
        List<RawdataMessage> taken = new ArrayList<>();
        long bytes = 0;
        Iterator<RawdataMessage> read = reading.pending.iterator();
        int known = reading.pending.size(); // the iterator is used only before readMore adds to the deque
        for (int i = 0; taken.size() < max; i++) {
            RawdataMessage message = i < known ? read.next() : readMore(reading);
            if (message == null || !taken.isEmpty() && bytes + size(message) > MAX_RECEIVE_BYTES) {
                break;
            }
            taken.add(message);
            bytes += size(message);
        }
        return taken;
    }

    /**
     * Reads one more message that is there already, into the pending ones; null if none.
     */
    private static RawdataMessage readMore(Reading reading) throws InterruptedException {
        RawdataMessage message = next(reading.consumer);
        if (message != null) {
            reading.pending.addLast(message);
        }
        return message;
    }

    private static ProtoWriter batch(List<RawdataMessage> messages, long batch) {
        ProtoWriter answer = new ProtoWriter();
        for (RawdataMessage message : messages) {
            answer.message(Protocol.MESSAGES, Protocol.message(message));
        }
        answer.number(Protocol.MESSAGES_BATCH, batch);
        return new ProtoWriter().message(Protocol.MESSAGES_RESULT, answer);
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
        reading.pending.clear(); // read before the seek, as a consumer's read-ahead
        reading.answered = 0;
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
     * A consumer, and the messages read from it that the host has not acknowledged: the last batch answered first
     * ({@code answered} of them), then those read ahead. Only the handle's receives and seeks, one at a time, touch
     * those; the count of seeks sent is kept as requests come.
     */
    private static final class Reading {

        final RawdataConsumer consumer;
        final AtomicLong seeks = new AtomicLong();
        final Deque<RawdataMessage> pending = new ArrayDeque<>();
        int answered;
        long batch;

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

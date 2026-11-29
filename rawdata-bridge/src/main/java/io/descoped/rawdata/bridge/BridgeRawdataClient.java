package io.descoped.rawdata.bridge;

import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.api.RawdataClosedException;
import io.descoped.rawdata.api.RawdataConsumer;
import io.descoped.rawdata.api.RawdataCursor;
import io.descoped.rawdata.api.RawdataException;
import io.descoped.rawdata.api.RawdataMessage;
import io.descoped.rawdata.api.RawdataMetadataClient;
import io.descoped.rawdata.api.RawdataProducer;
import io.descoped.rawdata.api.RawdataTopics;

import java.io.IOException;
import java.lang.ref.Cleaner;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The {@code bridge} provider: a rawdata client in a bridge process of its own, through the bridge protocol. It is
 * what a host in another language does, written in Java so that the contract tests run through the bridge; a Java
 * application has no reason to use it.
 * <p>
 * Configuration: {@code bridge.provider} names the provider the bridge runs, and every key that does not start with
 * {@code bridge.} is that provider's. {@code bridge.command} is the command that starts the bridge, its words separated
 * by whitespace. By default it is this JVM's {@code java}: with this JVM's module path (and class path) if the bridge is
 * a named module here, otherwise with its class path; {@code bridge.java-options} come before them.
 */
public final class BridgeRawdataClient implements RawdataClient {

    static final String PROVIDER = "bridge.provider";
    static final String COMMAND = "bridge.command";
    static final String JAVA_OPTIONS = "bridge.java-options";
    private static final Cleaner CURSORS = Cleaner.create();

    private final BridgeConnection connection;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ExecutorService threads;
    private final String bridgeVersion;
    private final List<String> providers;

    /**
     * Starts a bridge process and its client.
     *
     * @param configuration the configuration
     * @throws IllegalArgumentException if {@code bridge.provider} is missing, or the provider refuses its configuration
     * @throws RawdataException         if the bridge cannot start, or its provider cannot
     */
    public BridgeRawdataClient(Map<String, String> configuration) {
        this(start(configuration), configuration);
    }

    BridgeRawdataClient(BridgeConnection connection, Map<String, String> configuration) {
        this.connection = connection;
        AtomicInteger count = new AtomicInteger();
        this.threads = Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task, "rawdata-bridge-client-" + count.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        try {
            ProtoWriter open = new ProtoWriter().number(Protocol.OPEN_PROTOCOL_VERSION, RawdataBridge.PROTOCOL_VERSION);
            providerConfiguration(configuration).forEach((key, value) -> open.message(Protocol.CONFIGURATION,
                    new ProtoWriter().string(Protocol.MAP_KEY, key).string(Protocol.MAP_VALUE, value)));
            ProtoReader opened = call(Protocol.OPEN, open).message();
            String version = "";
            List<String> names = new ArrayList<>();
            while (opened.next()) {
                if (opened.field() == Protocol.OPENED_BRIDGE_VERSION) {
                    version = opened.string();
                } else if (opened.field() == Protocol.OPENED_PROVIDERS) {
                    names.add(opened.string());
                } else {
                    opened.skip();
                }
            }
            this.bridgeVersion = version;
            this.providers = List.copyOf(names);
        } catch (RuntimeException e) {
            threads.shutdownNow();
            connection.close();
            throw e;
        }
    }

    /**
     * The bridge's version, as it answered {@code Open}.
     *
     * @return the version, such as 3.2.0
     */
    public String bridgeVersion() {
        return bridgeVersion;
    }

    /**
     * The providers the bridge has, as it answered {@code Open}.
     *
     * @return their names
     */
    public List<String> providers() {
        return providers;
    }

    /**
     * The configuration the bridge's client gets: every key but the bridge's own, with the provider it runs.
     */
    static Map<String, String> providerConfiguration(Map<String, String> configuration) {
        String provider = configuration.get(PROVIDER);
        if (provider == null || provider.isBlank()) {
            throw new IllegalArgumentException("Missing configuration '" + PROVIDER + "': the provider the bridge runs");
        }
        Map<String, String> forwarded = new LinkedHashMap<>();
        configuration.forEach((key, value) -> {
            if (!key.startsWith("bridge.")) {
                forwarded.put(key, value);
            }
        });
        forwarded.put(PROVIDER_KEY, provider);
        return forwarded;
    }

    /**
     * The command that starts the bridge.
     */
    static List<String> commandOf(Map<String, String> configuration) {
        String configured = configuration.get(COMMAND);
        if (configured != null && !configured.isBlank()) {
            return Arrays.asList(configured.trim().split("\\s+"));
        }
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        String options = configuration.get(JAVA_OPTIONS);
        if (options != null && !options.isBlank()) {
            command.addAll(Arrays.asList(options.trim().split("\\s+")));
        }
        return withLauncher(command, RawdataBridge.class.getModule(), System.getProperty("java.class.path", ""),
                System.getProperty("jdk.module.path"));
    }

    /**
     * Adds what starts the bridge as this JVM runs it: the module path (and the class path beside it) when the bridge
     * is a named module, otherwise the class path.
     */
    static List<String> withLauncher(List<String> command, Module module, String classPath, String modulePath) {
        if (module.isNamed() && modulePath != null) { // as this JVM runs it: on the module path, the class path beside it
            command.addAll(List.of("-p", modulePath));
            if (!classPath.isBlank()) {
                command.addAll(List.of("-cp", classPath));
            }
            command.addAll(List.of("-m", module.getName() + "/" + RawdataBridge.class.getName()));
        } else {
            command.addAll(List.of("-cp", classPath, RawdataBridge.class.getName()));
        }
        return command;
    }

    private static BridgeConnection start(Map<String, String> configuration) {
        Objects.requireNonNull(configuration, "configuration");
        providerConfiguration(configuration); // refuses a missing provider before a process starts
        try {
            Process process = new ProcessBuilder(commandOf(configuration)).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            return new BridgeConnection(process);
        } catch (IOException e) {
            throw new RawdataException("Starting the rawdata bridge failed: " + e.getMessage(), e);
        }
    }

    /**
     * Sends a request and waits for its result. An interrupt does not stop the wait (the request runs in the bridge
     * either way); the thread's interrupt status is kept.
     */
    BridgeConnection.Result call(int call, ProtoWriter arguments) {
        return await(connection.send(call, arguments));
    }

    static BridgeConnection.Result await(CompletableFuture<BridgeConnection.Result> result) {
        boolean interrupted = false;
        try {
            for (; ; ) {
                try {
                    return result.get();
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (ExecutionException e) {
                    throw unwrap(e.getCause());
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * The exception a request failed with, as a fresh one of the same type with this thread's stack, the bridge's
     * as its cause; the protocol's exceptions are all unchecked.
     */
    static RuntimeException unwrap(Throwable failure) {
        Throwable cause = failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
        if (cause instanceof RuntimeException runtime) {
            return runtime;
        }
        if (cause instanceof Error error) {
            throw error;
        }
        return new RawdataException(cause.getMessage(), cause);
    }

    void checkOpen() {
        if (isClosed()) {
            throw new RawdataClosedException("The client is closed");
        }
    }

    BridgeConnection connection() {
        return connection;
    }

    ExecutorService threads() {
        return threads;
    }

    static long handle(BridgeConnection.Result result) {
        ProtoReader handle = result.message();
        while (handle.next()) {
            if (handle.field() == Protocol.HANDLE) {
                return handle.number();
            }
            handle.skip();
        }
        throw new ProtocolException("The rawdata bridge answered without a handle");
    }

    @Override
    public RawdataProducer producer(String topic) {
        checkOpen();
        RawdataTopics.requireValid(topic);
        long handle = handle(call(Protocol.OPEN_PRODUCER, new ProtoWriter().string(Protocol.TOPIC, topic)));
        return new BridgeProducer(this, topic, handle);
    }

    @Override
    public RawdataConsumer consumer(String topic, RawdataCursor cursor) {
        checkOpen();
        RawdataTopics.requireValid(topic);
        long cursorHandle = 0;
        if (cursor != null) {
            if (!(cursor instanceof BridgeCursor bridgeCursor) || bridgeCursor.client != this) {
                throw new IllegalArgumentException("The cursor is not one of this client's");
            }
            cursorHandle = bridgeCursor.handle;
        }
        long handle = handle(call(Protocol.OPEN_CONSUMER,
                new ProtoWriter().string(Protocol.TOPIC, topic).number(Protocol.CONSUMER_CURSOR, cursorHandle)));
        return new BridgeConsumer(this, topic, handle);
    }

    @Override
    public RawdataCursor cursorOf(String topic, UUID id, boolean inclusive) {
        checkOpen();
        RawdataTopics.requireValid(topic);
        Objects.requireNonNull(id, "id");
        return cursor(new ProtoWriter().string(Protocol.TOPIC, topic).bytes(Protocol.CURSOR_ID, Protocol.bytes(id))
                .bool(Protocol.CURSOR_INCLUSIVE, inclusive));
    }

    @Override
    public RawdataCursor cursorOf(String topic, String position, boolean inclusive, long approxTimestamp, Duration tolerance) {
        checkOpen();
        RawdataTopics.requireValid(topic);
        Objects.requireNonNull(tolerance, "tolerance");
        return cursor(new ProtoWriter().string(Protocol.TOPIC, topic).string(Protocol.CURSOR_POSITION, position)
                .bool(Protocol.CURSOR_INCLUSIVE, inclusive).number(Protocol.CURSOR_APPROX_TIMESTAMP, approxTimestamp)
                .number(Protocol.CURSOR_TOLERANCE_SECONDS, tolerance.getSeconds())
                .number(Protocol.CURSOR_TOLERANCE_NANOS, tolerance.getNano()));
    }

    private RawdataCursor cursor(ProtoWriter arguments) {
        long handle = handle(call(Protocol.OPEN_CURSOR, arguments));
        BridgeCursor cursor = new BridgeCursor(this, handle);
        BridgeConnection forget = connection;
        // a cursor no one holds any more is forgotten in the bridge; a closed bridge has forgotten it already
        CURSORS.register(cursor, () -> {
            if (forget.isOpen()) {
                forget.send(Protocol.CLOSE_HANDLE, new ProtoWriter().number(Protocol.HANDLE, handle));
            }
        });
        return cursor;
    }

    @Override
    public RawdataMessage lastMessage(String topic) {
        checkOpen();
        RawdataTopics.requireValid(topic);
        List<RawdataMessage> last = Protocol.readMessages(call(Protocol.LAST_MESSAGE, new ProtoWriter().string(Protocol.TOPIC, topic)).message());
        return last.isEmpty() ? null : last.get(0);
    }

    /**
     * Waits until what this client published to the topic is visible to consumers and durable: in the Avro providers,
     * the topic's open upload window is closed and uploaded; the others publish when the call returns.
     *
     * @param topic the topic
     * @throws RawdataException if an upload of the topic failed, such as {@link io.descoped.rawdata.api.RawdataWriterConflictException}
     */
    public void flush(String topic) {
        checkOpen();
        RawdataTopics.requireValid(topic);
        call(Protocol.FLUSH, new ProtoWriter().string(Protocol.TOPIC, topic));
    }

    @Override
    public RawdataMetadataClient metadata(String topic) {
        checkOpen();
        RawdataTopics.requireValid(topic);
        return new BridgeMetadata(this, topic);
    }

    @Override
    public boolean isClosed() {
        return closed.get() || !connection.isOpen();
    }

    /**
     * Closes the bridge's client, which closes its producers and consumers (the Avro providers upload their open
     * windows), then the bridge process.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            if (connection.isOpen()) {
                await(connection.send(Protocol.CLOSE, new ProtoWriter()));
            }
        } finally {
            threads.shutdownNow();
            connection.close();
        }
    }

    /**
     * A cursor in the bridge, by its handle.
     */
    static final class BridgeCursor implements RawdataCursor {

        final BridgeRawdataClient client;
        final long handle;

        BridgeCursor(BridgeRawdataClient client, long handle) {
            this.client = client;
            this.handle = handle;
        }
    }
}

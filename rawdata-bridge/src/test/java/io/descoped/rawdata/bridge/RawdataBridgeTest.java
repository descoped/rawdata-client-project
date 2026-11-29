package io.descoped.rawdata.bridge;

import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.api.RawdataClosedException;
import io.descoped.rawdata.api.RawdataConsumer;
import io.descoped.rawdata.api.RawdataCursor;
import io.descoped.rawdata.api.RawdataException;
import io.descoped.rawdata.api.RawdataMessage;
import io.descoped.rawdata.api.RawdataProducer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.Pipe;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The bridge's own behaviour, beyond the contract: its protocol's edges, its process and its configuration. Most run a
 * bridge in this JVM, over pipes.
 */
@Timeout(60)
class RawdataBridgeTest {

    private final List<AutoCloseable> opened = new ArrayList<>();

    @AfterEach
    void close() throws Exception {
        for (AutoCloseable closeable : opened) {
            closeable.close();
        }
    }

    /**
     * A bridge in this JVM: its serve() runs on a thread, and its exit status completes the future.
     */
    private final class InProcess implements AutoCloseable {
        final BridgeConnection connection;
        final CompletableFuture<Integer> exit = new CompletableFuture<>();
        final OutputStream toBridge;

        InProcess() throws IOException {
            Pipe requests = Pipe.open();
            Pipe responses = Pipe.open();
            InputStream bridgeIn = Channels.newInputStream(requests.source());
            OutputStream bridgeOut = Channels.newOutputStream(responses.sink());
            Thread server = new Thread(() -> {
                int status = new RawdataBridge(bridgeIn, bridgeOut).serve();
                exit.complete(status);
                try {
                    bridgeOut.close();
                } catch (IOException e) {
                    // the host is gone
                }
            }, "test-bridge");
            server.setDaemon(true);
            server.start();
            toBridge = Channels.newOutputStream(requests.sink());
            connection = new BridgeConnection(null, toBridge, Channels.newInputStream(responses.source()));
            opened.add(this);
        }

        BridgeConnection.Result call(int call, ProtoWriter arguments) {
            return BridgeRawdataClient.await(connection.send(call, arguments));
        }

        BridgeConnection.Result open() {
            return call(Protocol.OPEN, new ProtoWriter().message(Protocol.CONFIGURATION,
                    new ProtoWriter().string(Protocol.MAP_KEY, RawdataClient.PROVIDER_KEY).string(Protocol.MAP_VALUE, "memory")));
        }

        @Override
        public void close() {
            connection.close();
        }
    }

    private static Map<String, String> memory() {
        return Bridges.through(Map.of(RawdataClient.PROVIDER_KEY, "memory"));
    }

    private RawdataClient client() {
        RawdataClient client = RawdataClient.create(memory());
        opened.add(client);
        return client;
    }

    /**
     * Requests before Open, a second Open, and handles that are not open are answered with errors; the bridge goes on.
     */
    @Test
    void misusedRequestsAreAnsweredWithErrors() throws Exception {
        InProcess bridge = new InProcess();
        assertThrows(IllegalStateException.class, () -> bridge.call(Protocol.LAST_MESSAGE, new ProtoWriter().string(Protocol.TOPIC, "t")));
        assertEquals(Protocol.OK, bridge.open().field());
        assertThrows(IllegalStateException.class, bridge::open);
        ProtoWriter unknown = new ProtoWriter().number(Protocol.HANDLE, 42);
        assertThrows(RawdataClosedException.class, () -> bridge.call(Protocol.PUBLISH, unknown));
        assertThrows(RawdataClosedException.class, () -> bridge.call(Protocol.RECEIVE, unknown));
        assertThrows(RawdataClosedException.class, () -> bridge.call(Protocol.SEEK, unknown));
        assertEquals(Protocol.OK, bridge.call(Protocol.CLOSE_HANDLE, unknown).field(), "closing what is not open is fine");
        long producer = BridgeRawdataClient.handle(bridge.call(Protocol.OPEN_PRODUCER, new ProtoWriter().string(Protocol.TOPIC, "t")));
        assertThrows(RawdataClosedException.class, () -> bridge.call(Protocol.SEEK, new ProtoWriter().number(Protocol.HANDLE, producer)),
                "a producer is no consumer");
        assertThrows(NullPointerException.class, () -> bridge.call(Protocol.OPEN_PRODUCER, new ProtoWriter()), "no topic");
        assertThrows(IllegalArgumentException.class, () -> bridge.call(Protocol.OPEN_PRODUCER, new ProtoWriter().string(Protocol.TOPIC, "a/b")));
        assertEquals(Protocol.OK, bridge.call(Protocol.FLUSH, new ProtoWriter().string(Protocol.TOPIC, "t")).field(),
                "memory publishes when publish returns: nothing to flush");
        assertEquals(Protocol.OK, bridge.call(Protocol.CLOSE, new ProtoWriter()).field());
        assertEquals(0, bridge.exit.get(30, TimeUnit.SECONDS));
    }

    /**
     * A request the bridge does not know, or bytes that are not a request, break the protocol: the bridge exits with
     * status 1, and every request waiting fails.
     */
    @Test
    void aBrokenRequestEndsTheBridge() throws Exception {
        InProcess unknown = new InProcess();
        unknown.open();
        CompletableFuture<BridgeConnection.Result> waiting = unknown.connection.send(99, new ProtoWriter());
        assertEquals(1, unknown.exit.get(30, TimeUnit.SECONDS));
        RawdataException ended = assertThrows(RawdataException.class, () -> BridgeRawdataClient.await(waiting));
        assertTrue(ended.getMessage().contains("ended"), ended.getMessage());
        assertFalse(unknown.connection.isOpen());
        assertThrows(RawdataException.class, () -> unknown.call(Protocol.CLOSE, new ProtoWriter()), "and every later request");

        InProcess garbage = new InProcess();
        garbage.toBridge.write(new byte[]{3, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF});
        garbage.toBridge.flush();
        assertEquals(1, garbage.exit.get(30, TimeUnit.SECONDS));
    }

    /**
     * When the host's end of the input closes (the host exited), the bridge closes its client and exits normally.
     */
    @Test
    void theEndOfTheInputClosesTheBridge() throws Exception {
        InProcess bridge = new InProcess();
        bridge.open();
        bridge.toBridge.close();
        assertEquals(0, bridge.exit.get(30, TimeUnit.SECONDS));
    }

    /**
     * A receive answers at most about 16 MiB besides its first message, so a frame never grows past what one publish
     * may carry; the rest comes with the next receive.
     */
    @Test
    void aReceiveIsCutAtSixteenMebibytes() throws Exception {
        InProcess bridge = new InProcess();
        bridge.open();
        long producer = BridgeRawdataClient.handle(bridge.call(Protocol.OPEN_PRODUCER, new ProtoWriter().string(Protocol.TOPIC, "big")));
        ProtoWriter publish = new ProtoWriter().number(Protocol.HANDLE, producer);
        for (String position : List.of("a", "b", "c")) {
            publish.message(Protocol.PUBLISH_MESSAGES, Protocol.message(RawdataMessage.builder().position(position)
                    .put("payload", new byte[9 * 1024 * 1024]).build()));
        }
        bridge.call(Protocol.PUBLISH, publish);
        long consumer = BridgeRawdataClient.handle(bridge.call(Protocol.OPEN_CONSUMER, new ProtoWriter().string(Protocol.TOPIC, "big")));
        ProtoWriter receive = new ProtoWriter().number(Protocol.HANDLE, consumer).number(Protocol.RECEIVE_MAX_MESSAGES, 10)
                .number(Protocol.RECEIVE_TIMEOUT_MILLIS, 1000);
        assertEquals(2, Protocol.messages(bridge.call(Protocol.RECEIVE, receive).message()).size(), "18 MiB: cut after the second");
        assertEquals(1, Protocol.messages(bridge.call(Protocol.RECEIVE, receive).message()).size());
        assertEquals(0, Protocol.messages(bridge.call(Protocol.RECEIVE, new ProtoWriter().number(Protocol.HANDLE, consumer))
                .message()).size(), "nothing more, without waiting");
    }

    /**
     * The bridge provider's configuration: bridge.provider is required, the bridge's own keys stay with the host, and
     * the command is configurable.
     */
    @Test
    void theConfigurationOfTheBridgeProvider() {
        assertThrows(IllegalArgumentException.class, () -> RawdataClient.create(Map.of(RawdataClient.PROVIDER_KEY, "bridge")));
        Map<String, String> forwarded = BridgeRawdataClient.providerConfiguration(Map.of(RawdataClient.PROVIDER_KEY, "bridge",
                BridgeRawdataClient.PROVIDER, "filesystem", BridgeRawdataClient.COMMAND, "x", "filesystem.storage-folder", "/f"));
        assertEquals(Map.of(RawdataClient.PROVIDER_KEY, "filesystem", "filesystem.storage-folder", "/f"), forwarded);
        assertEquals(List.of("rawdata-bridge", "--flag"), BridgeRawdataClient.command(Map.of(BridgeRawdataClient.COMMAND, " rawdata-bridge  --flag ")));
        List<String> java = BridgeRawdataClient.command(Map.of(BridgeRawdataClient.JAVA_OPTIONS, "-Xmx64m -Dx=y"));
        assertEquals(List.of("-Xmx64m", "-Dx=y"), java.subList(1, 3));
        assertEquals(RawdataBridge.class.getName(), java.get(java.size() - 1));
        RawdataException missing = assertThrows(RawdataException.class, () -> RawdataClient.create(Map.of(
                RawdataClient.PROVIDER_KEY, "bridge", BridgeRawdataClient.PROVIDER, "memory",
                BridgeRawdataClient.COMMAND, "/no/such/rawdata-bridge")));
        assertTrue(missing.getMessage().contains("Starting the rawdata bridge"), missing.getMessage());
    }

    /**
     * A bridge that exits before it answers fails the client's start; one whose provider refuses its configuration
     * fails it with the provider's exception.
     */
    @Test
    void aBridgeThatCannotStartFailsTheClient() {
        Map<String, String> exits = new java.util.HashMap<>(memory());
        exits.put(BridgeRawdataClient.COMMAND, java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java") + " -version");
        RawdataException ended = assertThrows(RawdataException.class, () -> RawdataClient.create(exits));
        assertTrue(ended.getMessage().contains("ended"), ended.getMessage());
        Map<String, String> unknown = new java.util.HashMap<>(memory());
        unknown.put(BridgeRawdataClient.PROVIDER, "no-such-provider");
        assertThrows(RuntimeException.class, () -> RawdataClient.create(unknown));
    }

    /**
     * The client's own checks: a closed client refuses, a cursor of another client is refused, flush works for every
     * provider, and the metadata client goes to the bridge.
     */
    @Test
    void theClientsOwnChecks() throws Exception {
        RawdataClient client = client();
        RawdataClient other = client();
        RawdataCursor foreign = other.cursorOf("t", io.descoped.rawdata.api.RawdataIds.beginningOf(System.currentTimeMillis()), true);
        assertThrows(IllegalArgumentException.class, () -> client.consumer("t", foreign));
        ((BridgeRawdataClient) client).flush("t");
        client.metadata("t").put("k", new byte[]{1}).put("j", new byte[]{2}).remove("j");
        assertEquals(java.util.Set.of("k"), client.metadata("t").keys());
        assertEquals("t", client.metadata("t").topic());
        assertNull(client.metadata("t").get("none"));
        RawdataProducer producer = client.producer("t");
        RawdataConsumer consumer = client.consumer("t");
        assertEquals("t", producer.topic());
        assertEquals("t", consumer.topic());
        producer.publishAsync(RawdataMessage.builder().position("a").put("x", new byte[0]).build()).get(30, TimeUnit.SECONDS);
        assertEquals("a", consumer.receive(30, TimeUnit.SECONDS).position());
        producer.close();
        assertTrue(producer.isClosed());
        CompletableFuture<Void> late = producer.publishAsync(RawdataMessage.builder().position("b").build());
        assertInstanceOf(RawdataClosedException.class, assertThrows(java.util.concurrent.ExecutionException.class, late::get).getCause());
        client.close();
        assertTrue(client.isClosed());
        assertTrue(consumer.isClosed());
        consumer.close(); // after the client: nothing to do
        assertThrows(RawdataClosedException.class, () -> client.producer("t"));
        assertThrows(RawdataClosedException.class, () -> client.lastMessage("t"));
        assertThrows(RawdataClosedException.class, consumer::receiveAsync);
        client.close(); // twice is fine
    }
}

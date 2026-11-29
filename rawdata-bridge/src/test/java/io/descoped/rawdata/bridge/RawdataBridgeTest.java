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
        ProtoWriter topicT = new ProtoWriter().string(Protocol.TOPIC, "t");
        assertThrows(IllegalStateException.class, () -> bridge.call(Protocol.LAST_MESSAGE, topicT));
        ProtoWriter newer = new ProtoWriter().number(Protocol.OPEN_PROTOCOL_VERSION, RawdataBridge.PROTOCOL_VERSION + 1);
        assertThrows(UnsupportedOperationException.class, () -> bridge.call(Protocol.OPEN, newer), "a protocol it does not speak");
        ProtoWriter missing = new ProtoWriter().message(Protocol.CONFIGURATION,
                new ProtoWriter().string(Protocol.MAP_KEY, RawdataClient.PROVIDER_KEY).string(Protocol.MAP_VALUE, "nowhere"));
        RuntimeException unknownProvider = assertThrows(IllegalArgumentException.class, () -> bridge.call(Protocol.OPEN, missing));
        assertTrue(unknownProvider.getMessage().contains("memory"), "names the providers it has: " + unknownProvider.getMessage());
        BridgeConnection.Result openAnswer = bridge.open();
        assertEquals(Protocol.OPENED, openAnswer.field());
        ProtoReader answer = openAnswer.message();
        List<String> providers = new ArrayList<>();
        long version = 0;
        while (answer.next()) {
            if (answer.field() == Protocol.OPENED_PROTOCOL_VERSION) {
                version = answer.number();
            } else if (answer.field() == Protocol.OPENED_PROVIDERS) {
                providers.add(answer.string());
            } else {
                answer.skip();
            }
        }
        assertEquals(RawdataBridge.PROTOCOL_VERSION, version);
        assertTrue(providers.containsAll(List.of("discard", "filesystem", "memory")), providers.toString());
        assertFalse(providers.contains("bridge"), "a bridge in a bridge is no use");
        assertThrows(IllegalStateException.class, bridge::open);
        ProtoWriter unknown = new ProtoWriter().number(Protocol.HANDLE, 42);
        assertThrows(RawdataClosedException.class, () -> bridge.call(Protocol.PUBLISH, unknown));
        assertThrows(RawdataClosedException.class, () -> bridge.call(Protocol.RECEIVE, unknown));
        assertThrows(RawdataClosedException.class, () -> bridge.call(Protocol.SEEK, unknown));
        assertEquals(Protocol.OK, bridge.call(Protocol.CLOSE_HANDLE, unknown).field(), "closing what is not open is fine");
        long producer = BridgeRawdataClient.handle(bridge.call(Protocol.OPEN_PRODUCER, new ProtoWriter().string(Protocol.TOPIC, "t")));
        ProtoWriter seekProducer = new ProtoWriter().number(Protocol.HANDLE, producer);
        assertThrows(RawdataClosedException.class, () -> bridge.call(Protocol.SEEK, seekProducer), "a producer is no consumer");
        ProtoWriter noTopic = new ProtoWriter();
        assertThrows(NullPointerException.class, () -> bridge.call(Protocol.OPEN_PRODUCER, noTopic), "no topic");
        ProtoWriter badTopic = new ProtoWriter().string(Protocol.TOPIC, "a/b");
        assertThrows(IllegalArgumentException.class, () -> bridge.call(Protocol.OPEN_PRODUCER, badTopic));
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
        ProtoWriter close = new ProtoWriter();
        assertThrows(RawdataException.class, () -> unknown.call(Protocol.CLOSE, close), "and every later request");

        InProcess garbage = new InProcess();
        garbage.toBridge.write(new byte[]{3, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF});
        garbage.toBridge.flush();
        assertEquals(1, garbage.exit.get(30, TimeUnit.SECONDS));
    }

    /**
     * A request whose own fields are malformed is answered with an error, and its handle goes on: the publishes and
     * the close after it are answered too.
     */
    @Test
    void aMalformedCallIsAnsweredAndItsHandleGoesOn() throws Exception {
        InProcess bridge = new InProcess();
        bridge.open();
        long producer = BridgeRawdataClient.handle(bridge.call(Protocol.OPEN_PRODUCER, new ProtoWriter().string(Protocol.TOPIC, "t")));
        ProtoWriter fifteenByteId = new ProtoWriter().number(Protocol.HANDLE, producer).message(Protocol.PUBLISH_MESSAGES,
                new ProtoWriter().bytes(Protocol.MESSAGE_ID, new byte[15]).string(Protocol.MESSAGE_POSITION, "p"));
        CompletableFuture<BridgeConnection.Result> malformed = bridge.connection.send(Protocol.PUBLISH, fifteenByteId);
        ProtoWriter good = new ProtoWriter().number(Protocol.HANDLE, producer).message(Protocol.PUBLISH_MESSAGES,
                Protocol.message(RawdataMessage.builder().position("q").put("x", new byte[0]).build()));
        CompletableFuture<BridgeConnection.Result> after = bridge.connection.send(Protocol.PUBLISH, good);
        CompletableFuture<BridgeConnection.Result> closed = bridge.connection.send(Protocol.CLOSE_HANDLE,
                new ProtoWriter().number(Protocol.HANDLE, producer));
        assertThrows(IllegalArgumentException.class, () -> BridgeRawdataClient.await(malformed));
        assertEquals(Protocol.OK, BridgeRawdataClient.await(after).field());
        assertEquals(Protocol.OK, BridgeRawdataClient.await(closed).field());
        List<RawdataMessage> last = Protocol.readMessages(bridge.call(Protocol.LAST_MESSAGE, new ProtoWriter().string(Protocol.TOPIC, "t")).message());
        assertEquals("q", last.get(0).position());
    }

    /**
     * Close waits for the publishes sent before it, even when the host did not wait for their answers.
     */
    @Test
    void closeWaitsForThePublishesBeforeIt() throws Exception {
        InProcess bridge = new InProcess();
        bridge.open();
        long producer = BridgeRawdataClient.handle(bridge.call(Protocol.OPEN_PRODUCER, new ProtoWriter().string(Protocol.TOPIC, "t")));
        List<CompletableFuture<BridgeConnection.Result>> publishes = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            publishes.add(bridge.connection.send(Protocol.PUBLISH, new ProtoWriter().number(Protocol.HANDLE, producer)
                    .message(Protocol.PUBLISH_MESSAGES, Protocol.message(RawdataMessage.builder().position("p" + i)
                            .put("x", new byte[64 * 1024]).build()))));
        }
        assertEquals(Protocol.OK, bridge.call(Protocol.CLOSE, new ProtoWriter()).field());
        for (CompletableFuture<BridgeConnection.Result> publish : publishes) {
            assertEquals(Protocol.OK, BridgeRawdataClient.await(publish).field(), "answered before the client closed");
        }
        assertEquals(0, bridge.exit.get(30, TimeUnit.SECONDS));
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
     * One {@code Messages} answer.
     */
    private record Batch(List<String> positions, long number) {
    }

    private static Batch receive(InProcess bridge, long consumer, int max, long timeoutMillis, long ack) {
        ProtoReader answer = bridge.call(Protocol.RECEIVE, new ProtoWriter().number(Protocol.HANDLE, consumer)
                .number(Protocol.RECEIVE_MAX_MESSAGES, max).number(Protocol.RECEIVE_TIMEOUT_MILLIS, timeoutMillis)
                .number(Protocol.RECEIVE_ACK, ack)).message();
        List<String> positions = new ArrayList<>();
        long number = 0;
        while (answer.next()) {
            if (answer.field() == Protocol.MESSAGES) {
                positions.add(Protocol.message(answer.message()).position());
            } else if (answer.field() == Protocol.MESSAGES_BATCH) {
                number = answer.number();
            } else {
                answer.skip();
            }
        }
        return new Batch(positions, number);
    }

    private static long publish(InProcess bridge, String topic, int bytes, String... positions) {
        long producer = BridgeRawdataClient.handle(bridge.call(Protocol.OPEN_PRODUCER, new ProtoWriter().string(Protocol.TOPIC, topic)));
        ProtoWriter publish = new ProtoWriter().number(Protocol.HANDLE, producer);
        for (String position : positions) {
            publish.message(Protocol.PUBLISH_MESSAGES, Protocol.message(RawdataMessage.builder().position(position)
                    .put("payload", new byte[bytes]).build()));
        }
        bridge.call(Protocol.PUBLISH, publish);
        return producer;
    }

    private static long consumer(InProcess bridge, String topic) {
        return BridgeRawdataClient.handle(bridge.call(Protocol.OPEN_CONSUMER, new ProtoWriter().string(Protocol.TOPIC, topic)));
    }

    /**
     * A receive answers at most 16 MiB, or one larger message alone: a message that would carry an answer past it is
     * held back for the next receive, so a frame never grows past one message of the largest publish. A seek drops
     * the message held back, as it drops any read-ahead.
     */
    @Test
    void aReceiveIsCutAtSixteenMebibytes() throws IOException {
        InProcess bridge = new InProcess();
        bridge.open();
        publish(bridge, "big", 9 * 1024 * 1024, "a", "b", "c");
        long consumer = consumer(bridge, "big");
        long ack = 0;
        for (String position : List.of("a", "b", "c")) {
            Batch batch = receive(bridge, consumer, 10, 1000, ack);
            assertEquals(List.of(position), batch.positions(), "9 + 9 MiB is past 16: one at a time");
            ack = batch.number();
        }
        Batch none = receive(bridge, consumer, 10, 0, ack);
        assertEquals(List.of(), none.positions(), "nothing more, without waiting");
        assertEquals(0, none.number(), "an empty answer is no batch");

        publish(bridge, "big", 9 * 1024 * 1024, "d", "e");
        assertEquals(List.of("d"), receive(bridge, consumer, 10, 1000, ack).positions(), "d, with e held back");
        bridge.call(Protocol.SEEK, new ProtoWriter().number(Protocol.HANDLE, consumer).number(Protocol.SEEK_TIMESTAMP, 0));
        assertEquals(List.of("a"), receive(bridge, consumer, 10, 1000, ack).positions(),
                "the held message and the batch not acknowledged are dropped by the seek, which reads from the start");
    }

    /**
     * A batch the host did not acknowledge, because it lost the answer (a cancelled or timed-out receive), is answered
     * again under a new number; acknowledging an older number does not count; acknowledging it moves on.
     */
    @Test
    void aBatchNotAcknowledgedIsAnsweredAgain() throws IOException {
        InProcess bridge = new InProcess();
        bridge.open();
        publish(bridge, "acks", 1, "a", "b");
        long consumer = consumer(bridge, "acks");
        Batch first = receive(bridge, consumer, 10, 1000, 0);
        assertEquals(List.of("a", "b"), first.positions());
        Batch again = receive(bridge, consumer, 10, 1000, 0);
        assertEquals(first.positions(), again.positions(), "not acknowledged: the same messages");
        assertTrue(again.number() > first.number(), "under a new number");
        Batch stale = receive(bridge, consumer, 10, 1000, first.number());
        assertEquals(first.positions(), stale.positions(), "acknowledging the older number is no acknowledgement");
        publish(bridge, "acks", 1, "c");
        Batch next = receive(bridge, consumer, 10, 1000, stale.number());
        assertEquals(List.of("c"), next.positions());
        assertTrue(next.number() > stale.number(), "batches are numbered up");
    }

    /**
     * A batch answered again is cut to the count the receive asks for, and the rest stays pending: a host that lost a
     * batch of ten and then asks for one gets one, and loses none of the others.
     */
    @Test
    void aBatchAnsweredAgainKeepsToTheCountAskedFor() throws IOException {
        InProcess bridge = new InProcess();
        bridge.open();
        publish(bridge, "count", 1, "a", "b", "c");
        long consumer = consumer(bridge, "count");
        Batch lost = receive(bridge, consumer, 10, 1000, 0);
        assertEquals(List.of("a", "b", "c"), lost.positions());
        long ack = 0; // the host never got it
        List<String> delivered = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Batch one = receive(bridge, consumer, 1, 1000, ack);
            assertEquals(1, one.positions().size(), "at most the count asked for");
            delivered.addAll(one.positions());
            ack = one.number();
        }
        assertEquals(List.of("a", "b", "c"), delivered, "each once, in order");
        assertEquals(List.of(), receive(bridge, consumer, 10, 0, ack).positions());
    }

    /**
     * A seek answers a receive that waits for messages, empty, within a slice, without moving the consumer under a
     * later receive; the next receive reads from the seek's position, and once.
     */
    @Test
    @Timeout(30)
    void aSeekAnswersAWaitingReceive() throws IOException {
        InProcess bridge = new InProcess();
        bridge.open();
        publish(bridge, "wake", 1, "a", "b");
        long consumer = consumer(bridge, "wake");
        long ack = receive(bridge, consumer, 10, 1000, 0).number();
        CompletableFuture<BridgeConnection.Result> waiting = bridge.connection.send(Protocol.RECEIVE, new ProtoWriter()
                .number(Protocol.HANDLE, consumer).number(Protocol.RECEIVE_MAX_MESSAGES, 10)
                .number(Protocol.RECEIVE_TIMEOUT_MILLIS, 20_000).number(Protocol.RECEIVE_ACK, ack));
        long sent = System.nanoTime();
        bridge.call(Protocol.SEEK, new ProtoWriter().number(Protocol.HANDLE, consumer).number(Protocol.SEEK_TIMESTAMP, 0));
        ProtoReader woken = BridgeRawdataClient.await(waiting).message();
        assertTrue(System.nanoTime() - sent < TimeUnit.SECONDS.toNanos(10), "answered within a slice, not after 20 s");
        assertEquals(List.of(), Protocol.readMessages(woken), "the overtaken receive is answered empty");
        Batch again = receive(bridge, consumer, 10, 1000, ack);
        assertEquals(List.of("a", "b"), again.positions(), "read again from the start");
        assertEquals(List.of(), receive(bridge, consumer, 10, 300, again.number()).positions(), "and only once");
    }

    /**
     * The bridge provider's configuration: bridge.provider is required, the bridge's own keys stay with the host, and
     * the command is configurable.
     */
    @Test
    void theConfigurationOfTheBridgeProvider() {
        Map<String, String> noProvider = Map.of(RawdataClient.PROVIDER_KEY, "bridge");
        assertThrows(IllegalArgumentException.class, () -> RawdataClient.create(noProvider));
        Map<String, String> forwarded = BridgeRawdataClient.providerConfiguration(Map.of(RawdataClient.PROVIDER_KEY, "bridge",
                BridgeRawdataClient.PROVIDER, "filesystem", BridgeRawdataClient.COMMAND, "x", "filesystem.storage-folder", "/f"));
        assertEquals(Map.of(RawdataClient.PROVIDER_KEY, "filesystem", "filesystem.storage-folder", "/f"), forwarded);
        assertEquals(List.of("rawdata-bridge", "--flag"), BridgeRawdataClient.commandOf(Map.of(BridgeRawdataClient.COMMAND, " rawdata-bridge  --flag ")));
        List<String> java = BridgeRawdataClient.commandOf(Map.of(BridgeRawdataClient.JAVA_OPTIONS, "-Xmx64m -Dx=y"));
        assertEquals(List.of("-Xmx64m", "-Dx=y"), java.subList(1, 3));
        assertTrue(java.get(java.size() - 1).endsWith(RawdataBridge.class.getName()), "the main class, or module/main class: " + java);
        Module named = String.class.getModule();
        Module unnamed = getClass().getClassLoader().getUnnamedModule();
        assertEquals(List.of("-p", "/m", "-cp", "/c", "-m", "java.base/" + RawdataBridge.class.getName()),
                BridgeRawdataClient.withLauncher(new ArrayList<>(), named, "/c", "/m"), "as IntelliJ runs the tests");
        assertEquals(List.of("-p", "/m", "-m", "java.base/" + RawdataBridge.class.getName()),
                BridgeRawdataClient.withLauncher(new ArrayList<>(), named, "", "/m"), "on the module path alone");
        assertEquals(List.of("-cp", "/c", RawdataBridge.class.getName()),
                BridgeRawdataClient.withLauncher(new ArrayList<>(), unnamed, "/c", null), "as Maven and CI run them");
        Map<String, String> noSuchCommand = Map.of(RawdataClient.PROVIDER_KEY, "bridge", BridgeRawdataClient.PROVIDER, "memory",
                BridgeRawdataClient.COMMAND, "/no/such/rawdata-bridge");
        RawdataException missing = assertThrows(RawdataException.class, () -> RawdataClient.create(noSuchCommand));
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

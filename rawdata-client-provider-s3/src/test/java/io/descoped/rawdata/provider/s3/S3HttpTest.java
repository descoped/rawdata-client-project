package io.descoped.rawdata.provider.s3;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two transports against the JDK's HTTP server: what they send, what they read, and their deadlines.
 */
class S3HttpTest {

    /** HTTP/1.1 on HttpURLConnection, and the JDK's client (which speaks HTTP/1.1 to this server too). */
    enum Kind {
        URL_CONNECTION, JDK;

        S3Http transport() {
            return switch (this) {
                case URL_CONNECTION -> S3Http.urlConnection(null);
                case JDK -> S3Http.jdk(List.of(HttpClient.newHttpClient(), HttpClient.newHttpClient()));
            };
        }
    }

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aPutSendsItsHeadersAndBodyAndReadsTheAnswer(Kind kind) throws IOException {
        byte[] body = "more than one slice of bytes".getBytes(StandardCharsets.UTF_8);
        try (FakeServer server = new FakeServer(r -> new FakeServer.Answer(200, Map.of("ETag", "\"e\""), "ok".getBytes(StandardCharsets.UTF_8)));
             S3Http http = kind.transport()) {
            S3Http.Response response = http.send(new S3Http.Request("PUT", server.uri().resolve("/b/k%20x"),
                    Map.of("x-amz-thing", "v", "content-type", "avro/binary"), body, TIMEOUT));
            assertEquals(200, response.status());
            assertEquals("\"e\"", response.header("etag").orElseThrow(), "headers in any case");
            assertArrayEquals("ok".getBytes(StandardCharsets.UTF_8), response.body());
            FakeServer.Received received = server.last();
            assertEquals("PUT", received.method());
            assertEquals("/b/k%20x", received.path());
            assertEquals("v", received.header("x-amz-thing"));
            assertEquals("avro/binary", received.header("content-type"));
            assertEquals(String.valueOf(body.length), received.header("content-length"));
            assertArrayEquals(body, received.body());
        }
    }

    /**
     * A body cut short, a connection closed before Content-Length bytes came, is a failure that the client can retry,
     * never a complete answer.
     */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void aBodyCutShortIsAFailure(Kind kind) throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             S3Http http = kind.transport()) {
            Thread server = new Thread(() -> {
                try (Socket client = socket.accept()) {
                    InputStream in = client.getInputStream();
                    int matched = 0;
                    byte[] end = "\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
                    while (matched < end.length) { // the request's head
                        int b = in.read();
                        if (b < 0) {
                            return;
                        }
                        matched = b == end[matched] ? matched + 1 : (b == end[0] ? 1 : 0);
                    }
                    String answer = """
                            HTTP/1.1 206 Partial Content\r
                            Content-Length: 100\r
                            Content-Range: bytes 0-99/1000\r
                            \r
                            abc""";
                    client.getOutputStream().write(answer.getBytes(StandardCharsets.US_ASCII));
                    client.getOutputStream().flush();
                } catch (IOException e) {
                    // the test fails on the client's side
                }
            });
            server.start();
            URI uri = URI.create("http://127.0.0.1:" + socket.getLocalPort() + "/b/k");
            IOException failure = assertThrows(IOException.class,
                    () -> http.send(new S3Http.Request("GET", uri, Map.of("range", "bytes=0-99"), null, TIMEOUT)),
                    "3 of 100 bytes is not an answer");
            String message = String.valueOf(failure.getMessage());
            assertTrue(message.contains("cut short: 3 of 100") || message.contains("content-length: 100, bytes received: 3"),
                    "the body cut short, not another failure: " + failure);
            server.join(TimeUnit.SECONDS.toMillis(10));
            assertFalse(server.isAlive(), "the server answered and ended");
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void anEmptyBodyAndNoBodyAreSent(Kind kind) throws IOException {
        try (FakeServer server = new FakeServer(r -> FakeServer.Answer.of(200));
             S3Http http = kind.transport()) {
            http.send(new S3Http.Request("PUT", server.uri().resolve("/e"), Map.of(), new byte[0], TIMEOUT));
            assertEquals("0", server.last().header("content-length"));
            S3Http.Response get = http.send(new S3Http.Request("GET", server.uri().resolve("/g"), Map.of(), null, TIMEOUT));
            assertEquals(0, get.body().length);
            assertEquals(0, server.last().body().length);
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void anErrorIsAnAnswerWithItsBody(Kind kind) throws IOException {
        try (FakeServer server = new FakeServer(r -> FakeServer.Answer.error(404, "NoSuchKey"));
             S3Http http = kind.transport()) {
            S3Http.Response response = http.send(new S3Http.Request("GET", server.uri().resolve("/x"), Map.of(), null, TIMEOUT));
            assertEquals(404, response.status());
            assertEquals("NoSuchKey", S3Xml.error(response.body()).code());
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aHeadReadsTheHeadersOnly(Kind kind) throws IOException {
        try (FakeServer server = new FakeServer(r -> new FakeServer.Answer(200, Map.of("ETag", "\"h\""), null));
             S3Http http = kind.transport()) {
            S3Http.Response response = http.send(new S3Http.Request("HEAD", server.uri().resolve("/x"), Map.of(), null, TIMEOUT));
            assertEquals(200, response.status());
            assertEquals("\"h\"", response.header("ETag").orElseThrow());
            assertEquals(0, response.body().length);
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRedirectIsNotFollowed(Kind kind) throws IOException {
        try (FakeServer server = new FakeServer(r -> new FakeServer.Answer(301, Map.of("Location", "/elsewhere"), null));
             S3Http http = kind.transport()) {
            assertEquals(301, http.send(new S3Http.Request("GET", server.uri().resolve("/x"), Map.of(), null, TIMEOUT)).status());
            assertEquals(1, server.received().size());
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRequestPastItsDeadlineTimesOut(Kind kind) {
        CountDownLatch release = new CountDownLatch(1);
        try (FakeServer server = new FakeServer(r -> {
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return FakeServer.Answer.of(200);
        }); S3Http http = kind.transport()) {
            long start = System.nanoTime();
            assertThrows(HttpTimeoutException.class, () -> http.send(new S3Http.Request("PUT", server.uri().resolve("/slow"),
                    Map.of(), new byte[]{1, 2, 3}, Duration.ofMillis(300))));
            assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10), "ended at its deadline");
            release.countDown();
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void anInterruptedThreadSendsNothing(Kind kind) {
        try (FakeServer server = new FakeServer(r -> FakeServer.Answer.of(200));
             S3Http http = kind.transport()) {
            Thread.currentThread().interrupt();
            try {
                assertThrows(InterruptedIOException.class, () -> http.send(new S3Http.Request("GET", server.uri().resolve("/x"),
                        Map.of(), null, TIMEOUT)));
                assertTrue(Thread.currentThread().isInterrupted(), "the flag is kept");
            } finally {
                Thread.interrupted();
            }
            assertTrue(server.received().isEmpty());
        }
    }

    @Test
    void theVersionIsAConfigurationValue() {
        assertEquals(S3Http.Version.HTTP_1_1, S3Http.Version.of("k", "http-1-1"));
        assertEquals(S3Http.Version.HTTP_2, S3Http.Version.of("k", "http-2"));
        assertEquals("http-3", S3Http.Version.HTTP_3.value());
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> S3Http.Version.of("k", "h2"));
        assertTrue(refused.getMessage().contains("'k'"), refused.getMessage());
    }

    @Test
    void http2IsRefusedOnJava17BeforeTheFixOfAHangingRefusal() {
        S3Http.Version http2 = S3Http.Version.HTTP_2;
        Runtime.Version before = Runtime.Version.parse("17.0.16");
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> http2.jdk("s3.http.version", before));
        assertTrue(refused.getMessage().contains("JDK-8286171"), refused.getMessage());
        assertEquals(HttpClient.Version.HTTP_2, http2.jdk("s3.http.version", Runtime.Version.parse("17.0.17")));
        assertEquals(HttpClient.Version.HTTP_2, http2.jdk("s3.http.version", Runtime.Version.parse("21.0.1")));
    }

    @Test
    void http3NeedsAClientThatHasIt() {
        boolean has = List.of(HttpClient.Version.values()).toString().contains("HTTP_3");
        if (has) {
            assertEquals("HTTP_3", S3Http.Version.HTTP_3.jdk("k", Runtime.version()).name());
        } else {
            Runtime.Version java = Runtime.version();
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                    () -> S3Http.Version.HTTP_3.jdk("k", java));
            assertTrue(refused.getMessage().contains("Java 26"), refused.getMessage());
        }
    }

    @Test
    void theTransportForAVersion() throws IOException {
        try (FakeServer server = new FakeServer(r -> FakeServer.Answer.of(200))) {
            for (S3Http.Version version : List.of(S3Http.Version.HTTP_1_1, S3Http.Version.HTTP_2)) {
                if (version == S3Http.Version.HTTP_2 && Runtime.version().feature() == 17 && Runtime.version().update() < 17) {
                    continue;
                }
                try (S3Http http = S3Http.of(version, version == S3Http.Version.HTTP_1_1 ? 1 : 2, null, "k")) {
                    assertEquals(200, http.send(new S3Http.Request("GET", server.uri().resolve("/v"), Map.of(), null, TIMEOUT)).status());
                }
            }
        }
        List<HttpClient> none = List.of();
        assertThrows(IllegalArgumentException.class, () -> S3Http.jdk(none));
    }

    @Test
    void slicesFollowDemandAndANonPositiveRequestFails() {
        byte[] content = {1, 2, 3, 4, 5};
        List<Object> seen = new ArrayList<>();
        AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();
        Flow.Subscriber<ByteBuffer> subscriber = new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription s) {
                subscription.set(s);
            }

            @Override
            public void onNext(ByteBuffer item) {
                seen.add(item.remaining());
            }

            @Override
            public void onError(Throwable throwable) {
                seen.add(throwable.getClass().getSimpleName());
            }

            @Override
            public void onComplete() {
                seen.add("complete");
            }
        };
        new S3Http.Slices(content, 2).subscribe(subscriber);
        subscription.get().request(0);
        assertEquals(List.of("IllegalArgumentException"), seen);

        seen.clear();
        new S3Http.Slices(content, 2).subscribe(subscriber);
        subscription.get().request(1);
        assertEquals(List.of(2), seen);
        subscription.get().request(Long.MAX_VALUE);
        assertEquals(List.of(2, 2, 1, "complete"), seen);
        subscription.get().request(1);
        assertEquals(4, seen.size(), "nothing after completion");

        seen.clear();
        new S3Http.Slices(content, 2).subscribe(subscriber);
        subscription.get().cancel();
        subscription.get().request(5);
        assertFalse(seen.contains("complete"), "nothing after a cancel");
    }
}

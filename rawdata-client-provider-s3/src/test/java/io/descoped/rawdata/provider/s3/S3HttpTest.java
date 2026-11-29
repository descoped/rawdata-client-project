package io.descoped.rawdata.provider.s3;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.descoped.rawdata.provider.avro.AvroConfiguration;
import io.descoped.rawdata.provider.s3.test.S3Mock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.ContentStreamProvider;
import software.amazon.awssdk.http.ExecutableHttpRequest;
import software.amazon.awssdk.http.HttpExecuteRequest;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Authenticator;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link S3Http} through the S3 client the provider builds, against a local server playing S3.
 */
class S3HttpTest {

    private static final Duration SHORT = Duration.ofSeconds(1);

    private HttpServer server;
    private final Map<String, String> seen = new ConcurrentHashMap<>();
    private final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/", this::handle);
        server.start();
    }

    @AfterEach
    void stop() {
        release.countDown();
        server.stop(0);
    }

    private String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String key = exchange.getRequestURI().getPath();
        try (exchange) {
            byte[] body = exchange.getRequestBody().readAllBytes();
            seen.put("method", exchange.getRequestMethod());
            seen.put("body", new String(body, StandardCharsets.UTF_8));
            seen.put("body-length", String.valueOf(body.length));
            seen.put("content-length", String.valueOf(exchange.getRequestHeaders().getFirst("Content-Length")));
            seen.put("transfer-encoding", String.valueOf(exchange.getRequestHeaders().getFirst("Transfer-Encoding")));
            seen.put("if-none-match", String.valueOf(exchange.getRequestHeaders().getFirst("If-None-Match")));
            if (key.endsWith("/stall-headers")) {
                await();
                return;
            }
            if (key.endsWith("/stall-body")) {
                exchange.getResponseHeaders().add("ETag", "\"e\"");
                exchange.sendResponseHeaders(200, 100);
                OutputStream out = exchange.getResponseBody();
                out.write(new byte[10]);
                out.flush();
                await();
                return;
            }
            if (key.endsWith("/taken")) {
                byte[] error = ("<Error><Code>PreconditionFailed</Code><Message>taken</Message></Error>")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(412, error.length);
                exchange.getResponseBody().write(error);
                return;
            }
            exchange.getResponseHeaders().add("ETag", "\"e\"");
            exchange.getResponseHeaders().add("x-amz-meta-two", "a");
            exchange.getResponseHeaders().add("x-amz-meta-two", "b");
            byte[] content = "content".getBytes(StandardCharsets.UTF_8);
            if (exchange.getRequestMethod().equals("GET")) {
                exchange.sendResponseHeaders(200, content.length);
                exchange.getResponseBody().write(content);
            } else {
                exchange.sendResponseHeaders(200, -1);
            }
        }
    }

    private void await() {
        try {
            release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private S3Client client() {
        return S3Clients.client(endpoint(), Map.of(AvroConfiguration.RETRY_MAX_SECONDS, "1"),
                AnonymousCredentialsProvider.create());
    }

    /**
     * A put sends its body with its length, never chunked by HTTP, as S3 refuses a put without a length; the body is
     * as the SDK encodes it (with its checksum, {@code aws-chunked}).
     */
    @Test
    void aPutSendsItsBodyWithItsLength() {
        try (S3Client s3 = client()) {
            s3.putObject(put -> put.bucket(S3Mock.BUCKET).key("k").ifNoneMatch("*"),
                    RequestBody.fromString("hello", StandardCharsets.UTF_8));
        }
        assertEquals("PUT", seen.get("method"));
        assertTrue(seen.get("body").contains("hello"), seen.get("body"));
        assertEquals(seen.get("body-length"), seen.get("content-length"));
        assertEquals("null", seen.get("transfer-encoding"));
        assertEquals("*", seen.get("if-none-match"));
    }

    /**
     * A response's body, status and headers reach the SDK, a header of several values with all of them.
     */
    @Test
    void aResponseReachesTheSdk() {
        try (S3Client s3 = client()) {
            assertArrayEquals("content".getBytes(StandardCharsets.UTF_8),
                    s3.getObjectAsBytes(get -> get.bucket(S3Mock.BUCKET).key("k")).asByteArray());
            assertEquals(Map.of("two", "a,b"), s3.headObject(head -> head.bucket(S3Mock.BUCKET).key("k")).metadata());
        }
    }

    /**
     * A refused put is the SDK's 412, which the store reads as a taken segment number.
     */
    @Test
    void aRefusedPutIsTheServersAnswer() {
        try (S3Client s3 = client()) {
            RequestBody body = RequestBody.fromBytes(new byte[1024]);
            S3Exception refused = assertThrows(S3Exception.class, () -> s3.putObject(put -> put.bucket(S3Mock.BUCKET)
                    .key("taken").ifNoneMatch("*"), body));
            assertEquals(412, refused.statusCode());
        }
    }

    /**
     * A request whose response never comes ends at its attempt timeout.
     */
    @Test
    void aStalledResponseEndsAtTheAttemptTimeout() {
        try (S3Client s3 = client()) {
            assertTimeoutPreemptively(Duration.ofSeconds(20), () -> assertThrows(SdkClientException.class,
                    () -> s3.headObject(head -> head.bucket(S3Mock.BUCKET).key("stall-headers")
                            .overrideConfiguration(o -> o.apiCallAttemptTimeout(SHORT)))));
        }
    }

    /**
     * A read whose body stops halfway ends at its attempt timeout: the JDK's client has no read timeout, so the
     * SDK's abort must end it.
     */
    @Test
    void aStalledBodyEndsAtTheAttemptTimeout() {
        try (S3Client s3 = client()) {
            assertTimeoutPreemptively(Duration.ofSeconds(20), () -> assertThrows(SdkClientException.class,
                    () -> s3.getObjectAsBytes(get -> get.bucket(S3Mock.BUCKET).key("stall-body")
                            .overrideConfiguration(o -> o.apiCallAttemptTimeout(SHORT)))));
        }
    }

    /**
     * A request aborted before it is sent is never sent.
     */
    @Test
    void anAbortedRequestIsNotSent() {
        try (S3Http http = S3Http.of(HttpClient.Version.HTTP_1_1, 1, Duration.ofSeconds(5))) {
            ExecutableHttpRequest request = http.prepareRequest(HttpExecuteRequest.builder()
                    .request(SdkHttpRequest.builder().uri(URI.create(endpoint() + "/k")).method(SdkHttpMethod.PUT)
                            .putHeader("Content-Length", "1").putHeader("Expect", "100-continue")
                            .putHeader("Host", "ignored").build())
                    .contentStreamProvider(ContentStreamProvider.fromByteArray(new byte[1]))
                    .build());
            request.abort();
            assertThrows(IOException.class, request::call);
            assertNull(seen.get("method"));
        }
    }

    /**
     * A response's body aborted while it is read fails the read.
     */
    @Test
    void anAbortedBodyFailsItsRead() throws IOException {
        try (S3Http http = S3Http.of(HttpClient.Version.HTTP_1_1, 1, Duration.ofSeconds(5))) {
            ExecutableHttpRequest request = http.prepareRequest(HttpExecuteRequest.builder()
                    .request(SdkHttpRequest.builder().uri(URI.create(endpoint() + "/stall-body"))
                            .method(SdkHttpMethod.GET).build())
                    .build());
            InputStream body = request.call().responseBody().orElseThrow();
            assertEquals(10, body.readNBytes(10).length);
            request.abort();
            assertThrows(IOException.class, () -> body.readNBytes(90));
        }
    }

    /**
     * The clients are used in turn, one per connection.
     */
    @Test
    void connectionsAreClients() {
        try (S3Http http = S3Http.of(HttpClient.Version.HTTP_2, 3, Duration.ofSeconds(5))) {
            assertEquals(3, http.size());
            assertEquals("JdkHttp", http.clientName());
        }
    }

    /**
     * {@code s3.http.version} and {@code s3.http.connections}, with gcs's defaults and checks.
     */
    @Test
    void httpSettings() {
        assertEquals(new S3Http.Settings(HttpClient.Version.HTTP_1_1, 1), S3RawdataClientInitializer.httpSettings(Map.of()));
        assertEquals(new S3Http.Settings(HttpClient.Version.HTTP_2, 8),
                S3RawdataClientInitializer.httpSettings(Map.of("s3.http.version", "http-2")));
        assertEquals(new S3Http.Settings(HttpClient.Version.HTTP_2, 2),
                S3RawdataClientInitializer.httpSettings(Map.of("s3.http.version", "http-2", "s3.http.connections", "2")));
        assertEquals(new S3Http.Settings(HttpClient.Version.HTTP_1_1, 64),
                S3RawdataClientInitializer.httpSettings(Map.of("s3.http.connections", "64")));
        for (Map<String, String> invalid : List.of(Map.of("s3.http.connections", "65"),
                Map.of("s3.http.connections", "0"), Map.of("s3.http.version", "http-4"))) {
            assertThrows(IllegalArgumentException.class, () -> S3RawdataClientInitializer.httpSettings(invalid),
                    invalid.toString());
        }
    }

    /**
     * HTTP/2 is refused on a Java 17 runtime whose client waits out a refused {@code 100-continue}, and allowed from
     * 17.0.17 and on later releases; HTTP/1.1 is never refused.
     */
    @Test
    void http2NeedsAFixedJava17() {
        Runtime.Version flawed = Runtime.Version.parse("17.0.16");
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> S3Http.Version.HTTP_2.jdk("s3.http.version", flawed));
        assertTrue(refused.getMessage().contains("17.0.17"), refused.getMessage());
        assertEquals(HttpClient.Version.HTTP_2, S3Http.Version.HTTP_2.jdk("k", Runtime.Version.parse("17.0.17")));
        assertEquals(HttpClient.Version.HTTP_2, S3Http.Version.HTTP_2.jdk("k", Runtime.Version.parse("21")));
        assertEquals(HttpClient.Version.HTTP_1_1, S3Http.Version.HTTP_1_1.jdk("k", Runtime.Version.parse("17.0.1")));
    }

    /**
     * The clients answer a proxy's request for credentials through the JVM's default authenticator, as the SDK's
     * client did.
     */
    @Test
    void theJvmsAuthenticatorIsUsed() {
        Authenticator before = Authenticator.getDefault();
        Authenticator proxyCredentials = new Authenticator() {
        };
        Authenticator.setDefault(proxyCredentials);
        try (S3Http http = S3Http.of(HttpClient.Version.HTTP_1_1, 2, Duration.ofSeconds(5))) {
            assertEquals(Optional.of(proxyCredentials), http.client(0).authenticator());
            assertEquals(Optional.of(proxyCredentials), http.client(1).authenticator());
        } finally {
            Authenticator.setDefault(before);
        }
    }

    /**
     * A body without a length is refused before anything is sent: the JDK would send it chunked, which S3 refuses.
     */
    @Test
    void aBodyWithoutALengthIsRefused() {
        try (S3Http http = S3Http.of(HttpClient.Version.HTTP_1_1, 1, Duration.ofSeconds(5))) {
            HttpExecuteRequest request = HttpExecuteRequest.builder()
                    .request(SdkHttpRequest.builder().uri(URI.create(endpoint() + "/k")).method(SdkHttpMethod.PUT).build())
                    .contentStreamProvider(ContentStreamProvider.fromByteArray(new byte[1]))
                    .build();
            assertThrows(IllegalArgumentException.class, () -> http.prepareRequest(request));
            assertNull(seen.get("method"));
        }
    }

    /**
     * The provider's clients go through the proxy the JVM is configured with, as the SDK's client did; the JDK's
     * client takes it from the default proxy selector by itself.
     */
    @Test
    void theJvmsProxyIsUsed() {
        String host = System.getProperty("http.proxyHost");
        String port = System.getProperty("http.proxyPort");
        System.setProperty("http.proxyHost", "127.0.0.1");
        System.setProperty("http.proxyPort", String.valueOf(server.getAddress().getPort()));
        try (S3Client s3 = S3Clients.client("http://s3.example.invalid", Map.of(AvroConfiguration.RETRY_MAX_SECONDS, "1"),
                AnonymousCredentialsProvider.create())) {
            assertArrayEquals("content".getBytes(StandardCharsets.UTF_8),
                    s3.getObjectAsBytes(get -> get.bucket(S3Mock.BUCKET).key("k")).asByteArray(),
                    "the request reached the proxy, the only server there is");
        } finally {
            restore("http.proxyHost", host);
            restore("http.proxyPort", port);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    /**
     * HTTP/3 needs a runtime whose client has it, and is refused by name on one that has not.
     */
    @Test
    void http3NeedsARuntimeThatHasIt() {
        boolean has = List.of(HttpClient.Version.values()).stream().anyMatch(v -> v.name().equals("HTTP_3"));
        Map<String, String> http3 = Map.of("s3.http.version", "http-3");
        if (has) {
            assertEquals(1, S3RawdataClientInitializer.httpSettings(http3).connections());
        } else {
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                    () -> S3RawdataClientInitializer.httpSettings(http3));
            assertTrue(refused.getMessage().contains("s3.http.version"), refused.getMessage());
            assertTrue(refused.getMessage().contains("Java 26"), refused.getMessage());
        }
    }
}

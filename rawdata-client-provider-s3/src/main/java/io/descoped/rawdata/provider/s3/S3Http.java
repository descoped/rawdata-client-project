package io.descoped.rawdata.provider.s3;

import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.http.ContentStreamProvider;
import software.amazon.awssdk.http.ExecutableHttpRequest;
import software.amazon.awssdk.http.HttpExecuteRequest;
import software.amazon.awssdk.http.HttpExecuteResponse;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.http.SdkHttpResponse;
import software.amazon.awssdk.utils.AttributeMap;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.Authenticator;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * The AWS SDK's HTTP client on the JDK's {@link HttpClient}: HTTP/1.1, HTTP/2 and, on a runtime that has it (Java 26
 * and later), HTTP/3, as {@code s3.http.version} chooses. Against AWS S3, which speaks HTTP/1.1 only, every version
 * ends up on HTTP/1.1; an S3-compatible store may speak HTTP/2. The JDK's client keeps one connection per host for
 * HTTP/2 and HTTP/3, so several clients, used in turn ({@code s3.http.connections}), give several connections; for
 * HTTP/1.1 it opens a connection per concurrent request from its own pool, so one client is enough. The clients
 * follow the JVM's proxy settings, as the JDK's client does by itself, and answer a proxy's request for credentials
 * through the JVM's default {@link Authenticator}, as {@code HttpURLConnection} does.
 * <p>
 * A request's body is sent with its length, as S3 refuses a put without one. {@code Expect: 100-continue}, which
 * the SDK asks for on puts, is asked for through the JDK's builder, so a refused put (a taken segment number, 412)
 * is answered before its body is sent. The JDK's client waits for the {@code 100} with no fallback, so a store or
 * proxy that ignores {@code Expect} holds a put until its attempt timeout; AWS S3 answers it. The JDK sets {@code Content-Length}, {@code Expect}, {@code Host} and
 * {@code Connection} itself and refuses them as headers. {@link ExecutableHttpRequest#abort()}, which the SDK calls
 * when an attempt times out, cancels the exchange and closes the response body, so a stalled attempt ends.
 */
final class S3Http implements SdkHttpClient {

    /** The connect timeout of every client. */
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    /** The headers the JDK's client sets itself and refuses from the caller. */
    private static final Set<String> RESTRICTED = Set.of("connection", "content-length", "expect", "host", "upgrade");

    /**
     * {@code HttpClient.shutdown()}, on a runtime that has it (Java 21 and later), looked up by name so the class
     * files stay Java 17; on Java 17 a client's thread ends when it is collected.
     */
    private static final MethodHandle SHUTDOWN = shutdown();

    /**
     * The values of {@code s3.http.version}.
     */
    enum Version {
        HTTP_1_1, HTTP_2, HTTP_3;

        /**
         * The JDK's version; HTTP/3 needs a JDK whose client has it (26 and later), and HTTP/2 a JDK whose client
         * answers a refused {@code Expect: 100-continue} (17.0.17 and later on Java 17).
         *
         * @throws IllegalArgumentException if this JDK's client has no such version, or has it with that flaw
         */
        HttpClient.Version jdk(String key) {
            return jdk(key, Runtime.version());
        }

        HttpClient.Version jdk(String key, Runtime.Version runtime) {
            if (this == HTTP_2 && runtime.feature() == 17 && runtime.update() < 17) {
                // JDK-8286171: a put refused without a 100 (a taken segment, 412) waited until its timeout
                throw new IllegalArgumentException("Configuration '" + key + "' is http-2, which needs Java 17.0.17"
                        + " or later on Java 17 (JDK-8286171: a refused put waits until its timeout); this is Java "
                        + runtime);
            }
            try {
                return HttpClient.Version.valueOf(name());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Configuration '" + key + "' is " + name().toLowerCase(Locale.ROOT)
                        .replace('_', '-') + ", which needs a Java runtime whose HTTP client has it (Java 26 or later);"
                        + " this is Java " + runtime.feature(), e);
            }
        }
    }

    /**
     * The HTTP version the clients prefer, and how many clients.
     *
     * @param version     the version
     * @param connections the number of clients, at least 1
     */
    record Settings(HttpClient.Version version, int connections) {
    }

    private final List<HttpClient> clients;
    private final Duration responseTimeout;
    private final AtomicInteger next = new AtomicInteger();

    private S3Http(List<HttpClient> clients, Duration responseTimeout) {
        this.clients = List.copyOf(clients);
        this.responseTimeout = responseTimeout;
    }

    /**
     * Clients of the given version.
     *
     * @param version         the HTTP version the clients prefer; the server may answer with a lower one
     * @param connections     how many clients, at least 1
     * @param responseTimeout how long a request may take, from its start (sending its body included) until its
     *                        response's headers
     */
    static S3Http of(HttpClient.Version version, int connections, Duration responseTimeout) {
        // the JDK's client takes the JVM's proxy settings from the default proxy selector by itself; a proxy's
        // credentials only from an authenticator it is given, where HttpURLConnection asks the default one itself
        HttpClient.Builder builder = HttpClient.newBuilder().version(version).connectTimeout(CONNECT_TIMEOUT);
        Authenticator authenticator = Authenticator.getDefault();
        if (authenticator != null) {
            builder.authenticator(authenticator);
        }
        return of(builder, connections, responseTimeout);
    }

    /**
     * Clients from a builder, as the tests give one that trusts their own certificate.
     */
    static S3Http of(HttpClient.Builder builder, int connections, Duration responseTimeout) {
        List<HttpClient> clients = new ArrayList<>(connections);
        for (int i = 0; i < connections; i++) {
            clients.add(builder.build());
        }
        return new S3Http(clients, responseTimeout);
    }

    /**
     * A builder the SDK builds the client from, so the S3 client owns it and closes it with itself.
     */
    static Builder builder(HttpClient.Version version, int connections, Duration responseTimeout) {
        return new Builder(() -> of(version, connections, responseTimeout));
    }

    /**
     * A builder of a client made elsewhere (the tests' own), which the S3 client then owns.
     */
    static Builder builder(S3Http http) {
        return new Builder(() -> http);
    }

    /**
     * Builds the client when the SDK builds the S3 client.
     */
    static final class Builder implements SdkHttpClient.Builder<Builder> {
        private final Supplier<S3Http> http;

        private Builder(Supplier<S3Http> http) {
            this.http = http;
        }

        @Override
        public SdkHttpClient buildWithDefaults(AttributeMap serviceDefaults) {
            return http.get();
        }
    }

    int size() {
        return clients.size();
    }

    /**
     * One of the clients, for the tests.
     */
    HttpClient client(int index) {
        return clients.get(index);
    }

    @Override
    public String clientName() {
        return "JdkHttp";
    }

    @Override
    public ExecutableHttpRequest prepareRequest(HttpExecuteRequest request) {
        HttpClient client = clients.get(Math.floorMod(next.getAndIncrement(), clients.size()));
        return new Exchange(client, request(request));
    }

    private HttpRequest request(HttpExecuteRequest execute) {
        SdkHttpRequest sdk = execute.httpRequest();
        HttpRequest.Builder builder = HttpRequest.newBuilder(sdk.getUri()).timeout(responseTimeout);
        boolean[] expectContinue = {false};
        sdk.forEachHeader((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.equals("expect")) {
                expectContinue[0] = values.stream().anyMatch(value -> value.equalsIgnoreCase("100-continue"));
            } else if (!RESTRICTED.contains(lower)) {
                values.forEach(value -> builder.header(name, value));
            }
        });
        builder.expectContinue(expectContinue[0]);
        Optional<ContentStreamProvider> content = execute.contentStreamProvider();
        HttpRequest.BodyPublisher body;
        if (content.isEmpty()) {
            body = HttpRequest.BodyPublishers.noBody();
        } else {
            // S3 refuses a put without a length, and the JDK would send a body of unknown length chunked
            String length = sdk.firstMatchingHeader("Content-Length").orElseThrow(() -> new IllegalArgumentException(
                    "A request body without Content-Length: " + sdk.method() + " " + sdk.getUri()));
            body = HttpRequest.BodyPublishers.fromPublisher(
                    HttpRequest.BodyPublishers.ofInputStream(content.get()::newStream), Long.parseLong(length.trim()));
        }
        return builder.method(sdk.method().name(), body).build();
    }

    /**
     * One request: sent on the caller's thread, aborted by the SDK's attempt timeout from another.
     */
    private static final class Exchange implements ExecutableHttpRequest {
        private final HttpClient client;
        private final HttpRequest request;
        private final AtomicReference<CompletableFuture<HttpResponse<InputStream>>> sent = new AtomicReference<>();
        private final AtomicReference<InputStream> body = new AtomicReference<>();
        private volatile boolean aborted;

        private Exchange(HttpClient client, HttpRequest request) {
            this.client = client;
            this.request = request;
        }

        @Override
        public HttpExecuteResponse call() throws IOException {
            if (aborted) {
                throw new IOException("The request to " + request.uri() + " was aborted");
            }
            CompletableFuture<HttpResponse<InputStream>> future = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
            sent.set(future);
            if (aborted) {
                future.cancel(true);
            }
            HttpResponse<InputStream> response;
            try {
                response = future.get();
            } catch (InterruptedException e) {
                future.cancel(true);
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Interrupted while sending " + request.method() + " " + request.uri());
            } catch (ExecutionException e) {
                throw failure(e.getCause());
            } catch (CancellationException e) {
                throw new IOException("The request to " + request.uri() + " was aborted", e);
            }
            body.set(response.body());
            if (aborted) {
                closeQuietly(response.body());
            }
            SdkHttpResponse.Builder sdk = SdkHttpResponse.builder().statusCode(response.statusCode());
            for (Map.Entry<String, List<String>> header : response.headers().map().entrySet()) {
                if (!header.getKey().startsWith(":")) { // HTTP/2 pseudo-headers are not headers
                    sdk.putHeader(header.getKey(), header.getValue());
                }
            }
            return HttpExecuteResponse.builder()
                    .response(sdk.build())
                    .responseBody(AbortableInputStream.create(response.body(), this::abort))
                    .build();
        }

        private IOException failure(Throwable cause) {
            if (cause instanceof IOException io) {
                return io;
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            return new IOException("Sending " + request.method() + " " + request.uri() + " failed", cause);
        }

        @Override
        public void abort() {
            aborted = true;
            CompletableFuture<HttpResponse<InputStream>> future = sent.get();
            if (future != null) {
                future.cancel(true);
            }
            InputStream stream = body.get();
            if (stream != null) {
                closeQuietly(stream);
            }
        }

        private static void closeQuietly(InputStream stream) {
            try {
                stream.close();
            } catch (IOException e) {
                // the exchange is being given up: a failure to close it says nothing more
            }
        }
    }

    /**
     * Shuts the clients down without waiting for requests in flight, on Java 21 and later.
     */
    @Override
    public void close() {
        if (SHUTDOWN != null) {
            for (HttpClient client : clients) {
                try {
                    SHUTDOWN.invokeExact(client);
                } catch (RuntimeException | Error e) {
                    throw e;
                } catch (Throwable e) { // NOSONAR: shutdown() declares no checked exception
                    throw new IllegalStateException("Shutting down an HTTP client failed", e);
                }
            }
        }
    }

    private static MethodHandle shutdown() {
        try {
            return MethodHandles.publicLookup().findVirtual(HttpClient.class, "shutdown", MethodType.methodType(void.class));
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return null; // Java 17 to 20
        }
    }
}

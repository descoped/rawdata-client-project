package io.descoped.rawdata.provider.s3;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * How the provider sends its requests to S3, with no library: HTTP/1.1 on the JDK's {@link HttpURLConnection}, and
 * HTTP/2 and HTTP/3 on the JDK's {@link HttpClient}, as {@code s3.http.version} chooses.
 * <p>
 * HTTP/1.1 is the default and all that AWS S3 speaks. It runs on {@code HttpURLConnection}, which uploaded segments to
 * S3 in eu-north-1 as fast as the AWS SDK did, and the JDK's {@code HttpClient} on HTTP/1.1 did not (the s3 module's
 * docs give the figures). It opens a connection per concurrent request and keeps idle ones in the
 * JVM's keep-alive cache ({@code http.keepAlive}, {@code http.maxConnections}, which are the application's to set). A
 * request's time is bounded by a timer of the transport's own that closes its connection at its deadline, since
 * {@code HttpURLConnection} bounds only each read, never a write.
 * <p>
 * HTTP/2 and HTTP/3 run on {@code HttpClient}s used in turn ({@code s3.http.connections}), each keeping one connection
 * per host; a body is given to them in slices of {@link #SLICE_BYTES}, wrapped, not copied. Against AWS S3 they end
 * up on HTTP/1.1; an S3-compatible store may speak HTTP/2.
 * <p>
 * Both follow the JVM's proxy settings. The JDK's client is given no {@code Authenticator}: with one, it turns a 401
 * without {@code WWW-Authenticate} into an {@code IOException}. A request on an interrupted thread fails at once with
 * {@link InterruptedIOException}, as the gcs provider's; once sent, an {@code HttpURLConnection} request is not ended
 * by an interrupt, only by its deadline. A request that passes its deadline fails with {@link HttpTimeoutException}.
 */
abstract class S3Http implements AutoCloseable {

    /** The connect timeout of every request. */
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    /** The size of the slices a body is given to the JDK's {@code HttpClient} in. */
    static final int SLICE_BYTES = 1 << 20;

    private static final int ERROR = 400;
    private static final int NO_CONTENT = 204;
    private static final int NOT_MODIFIED = 304;

    /**
     * {@code HttpClient.shutdown()}, on a runtime that has it (Java 21 and later), looked up by name so the class
     * files stay Java 17; on Java 17 a client's thread ends when it is collected.
     */
    private static final MethodHandle SHUTDOWN = shutdown();

    /**
     * A request.
     *
     * @param method  the HTTP method
     * @param uri     the URI, encoded as it is sent
     * @param headers the headers, signed ones included; never {@code Host} or {@code Content-Length}, which the
     *                transport sets
     * @param body    the body, sent as it is and never copied; null for none
     * @param timeout how long the request may take, from its start until its whole answer is read
     */
    record Request(String method, URI uri, Map<String, String> headers, byte[] body, Duration timeout) {
        Request {
            Objects.requireNonNull(method, "method");
            Objects.requireNonNull(uri, "uri");
            Objects.requireNonNull(headers, "headers");
            Objects.requireNonNull(timeout, "timeout");
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Request that && method.equals(that.method) && uri.equals(that.uri)
                    && headers.equals(that.headers) && Arrays.equals(body, that.body) && timeout.equals(that.timeout);
        }

        @Override
        public int hashCode() {
            return Objects.hash(method, uri, headers, Arrays.hashCode(body), timeout);
        }

        /** The request without its headers, which hold the signature, or its body. */
        @Override
        public String toString() {
            return method + " " + uri + (body == null ? "" : " (" + body.length + " bytes)");
        }
    }

    /**
     * An answer.
     *
     * @param status  the HTTP status
     * @param headers the headers, by name in any case
     * @param body    the body, empty if none
     */
    record Response(int status, Map<String, List<String>> headers, byte[] body) {

        Response {
            headers = caseInsensitive(headers);
            Objects.requireNonNull(body, "body");
        }

        /**
         * The first value of a header.
         *
         * @param name the name, in any case
         * @return the value, if the answer has it
         */
        Optional<String> header(String name) {
            List<String> values = headers.get(name);
            return values == null || values.isEmpty() ? Optional.empty() : Optional.ofNullable(values.get(0));
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Response that && status == that.status && headers.equals(that.headers)
                    && Arrays.equals(body, that.body);
        }

        @Override
        public int hashCode() {
            return Objects.hash(status, headers, Arrays.hashCode(body));
        }

        @Override
        public String toString() {
            return "Response{status=" + status + ", " + body.length + " bytes}";
        }

        /**
         * Headers by name in any case, without {@code HttpURLConnection}'s status line (named null).
         */
        private static Map<String, List<String>> caseInsensitive(Map<String, List<String>> received) {
            Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            received.forEach((name, values) -> {
                if (name != null) { // HttpURLConnection gives the status line under null
                    headers.put(name, List.copyOf(values));
                }
            });
            return Collections.unmodifiableMap(headers);
        }
    }

    /**
     * The values of {@code s3.http.version}.
     */
    enum Version {
        HTTP_1_1, HTTP_2, HTTP_3;

        /**
         * The version a configuration value names.
         *
         * @param key   the configuration key, for the message
         * @param value {@code http-1-1}, {@code http-2} or {@code http-3}
         * @return the version
         * @throws IllegalArgumentException if the value is none of those
         */
        static Version of(String key, String value) {
            for (Version version : values()) {
                if (version.value().equals(value)) {
                    return version;
                }
            }
            throw new IllegalArgumentException("Configuration '" + key + "' must be http-1-1, http-2 or http-3: " + value);
        }

        /**
         * The configuration value.
         *
         * @return {@code http-1-1}, {@code http-2} or {@code http-3}
         */
        String value() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }

        /**
         * The JDK's {@code HttpClient} version; HTTP/3 needs a JDK whose client has it (26 and later), and HTTP/2 one
         * whose client answers a refused {@code Expect: 100-continue} (17.0.17 and later on Java 17).
         *
         * @param key     the configuration key, for the message
         * @param runtime the Java runtime
         * @return the version
         * @throws IllegalArgumentException if this JDK's client has no such version, or has it with that flaw
         */
        HttpClient.Version jdk(String key, Runtime.Version runtime) {
            if (this == HTTP_2 && runtime.feature() == 17 && runtime.update() < 17) {
                // JDK-8286171: a request refused without a 100 waited until its timeout
                throw new IllegalArgumentException("Configuration '" + key + "' is http-2, which needs Java 17.0.17"
                        + " or later on Java 17 (JDK-8286171: a refused request waits until its timeout); this is Java "
                        + runtime);
            }
            try {
                return HttpClient.Version.valueOf(name());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Configuration '" + key + "' is " + value() + ", which needs a Java"
                        + " runtime whose HTTP client has it (Java 26 or later); this is Java " + runtime.feature(), e);
            }
        }
    }

    /**
     * Sends a request and reads its whole answer, whatever its status.
     *
     * @param request the request
     * @return the answer
     * @throws HttpTimeoutException   if the request passed its deadline
     * @throws InterruptedIOException if the thread was interrupted
     * @throws IOException            if the request failed
     */
    abstract Response send(Request request) throws IOException;

    /**
     * Frees the transport's threads and connections; requests in flight end.
     */
    @Override
    public abstract void close();

    /**
     * The transport for a version.
     *
     * @param version     the HTTP version
     * @param connections the number of {@code HttpClient}s for HTTP/2 and HTTP/3; must be 1 for HTTP/1.1
     * @param ssl         the TLS context, or null for the JVM's default
     * @param key         the configuration key of the version, for messages
     * @return the transport
     * @throws IllegalArgumentException if the runtime cannot serve the version
     */
    static S3Http of(Version version, int connections, SSLContext ssl, String key) {
        if (version == Version.HTTP_1_1) {
            return urlConnection(ssl);
        }
        HttpClient.Version jdk = version.jdk(key, Runtime.version());
        List<HttpClient> clients = new ArrayList<>(connections);
        for (int i = 0; i < connections; i++) {
            HttpClient.Builder builder = HttpClient.newBuilder().version(jdk).connectTimeout(CONNECT_TIMEOUT);
            if (ssl != null) {
                builder.sslContext(ssl);
            }
            clients.add(builder.build());
        }
        return jdk(clients);
    }

    /**
     * HTTP/1.1 on {@link HttpURLConnection}.
     *
     * @param ssl the TLS context, or null for the JVM's default
     * @return the transport
     */
    static S3Http urlConnection(SSLContext ssl) {
        return new UrlConnection(ssl);
    }

    /**
     * The JDK's {@link HttpClient}s, used in turn.
     *
     * @param clients the clients, at least one; closed with the transport on Java 21 and later
     * @return the transport
     */
    static S3Http jdk(List<HttpClient> clients) {
        if (clients.isEmpty()) {
            throw new IllegalArgumentException("No HTTP client");
        }
        return new Jdk(clients);
    }

    private static InterruptedIOException interrupted(Request request, InterruptedException cause) {
        InterruptedIOException interrupted = new InterruptedIOException(request.method() + " " + request.uri() + " was interrupted");
        interrupted.initCause(cause);
        return interrupted;
    }

    private static final class UrlConnection extends S3Http {
        private final SSLContext ssl;
        // the deadlines of requests: one daemon thread, which closes a connection whose request is late
        private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "rawdata-s3-request-deadlines");
            thread.setDaemon(true);
            return thread;
        });

        UrlConnection(SSLContext ssl) {
            this.ssl = ssl;
        }

        @Override
        Response send(Request request) throws IOException {
            if (Thread.currentThread().isInterrupted()) {
                throw interrupted(request, new InterruptedException());
            }
            HttpURLConnection connection = (HttpURLConnection) request.uri().toURL().openConnection();
            if (ssl != null && connection instanceof HttpsURLConnection https) {
                https.setSSLSocketFactory(ssl.getSocketFactory());
            }
            long timeout = Math.max(1, request.timeout().toMillis());
            connection.setRequestMethod(request.method());
            connection.setInstanceFollowRedirects(false); // a redirect from S3 (another region) is an answer, not followed
            connection.setUseCaches(false);
            connection.setConnectTimeout((int) Math.min(CONNECT_TIMEOUT.toMillis(), timeout));
            connection.setReadTimeout((int) Math.min(Integer.MAX_VALUE, timeout));
            request.headers().forEach(connection::setRequestProperty);
            AtomicBoolean late = new AtomicBoolean();
            ScheduledFuture<?> deadline = deadlines.schedule(() -> {
                late.set(true);
                connection.disconnect();
            }, timeout, TimeUnit.MILLISECONDS);
            try {
                return exchange(connection, request.body());
            } catch (SocketTimeoutException e) { // the connect or read timeout, at the same deadline
                HttpTimeoutException timedOut = new HttpTimeoutException(request.method() + " " + request.uri()
                        + " timed out after " + request.timeout());
                timedOut.initCause(e);
                throw timedOut;
            } catch (IOException e) {
                if (late.get()) {
                    HttpTimeoutException timedOut = new HttpTimeoutException(request.method() + " " + request.uri()
                            + " timed out after " + request.timeout());
                    timedOut.initCause(e);
                    throw timedOut;
                }
                throw e;
            } finally {
                deadline.cancel(false);
            }
        }

        private static Response exchange(HttpURLConnection connection, byte[] body) throws IOException {
            if (body != null) {
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(body.length);
                try (OutputStream out = connection.getOutputStream()) {
                    out.write(body);
                }
            }
            int status = connection.getResponseCode();
            InputStream answer = status >= ERROR ? connection.getErrorStream() : connection.getInputStream();
            byte[] read;
            if (answer == null) {
                read = new byte[0];
            } else {
                try (answer) { // read to the end, so the connection goes back to the keep-alive cache
                    read = answer.readAllBytes();
                }
            }
            long expected = "HEAD".equals(connection.getRequestMethod()) || status == NO_CONTENT || status == NOT_MODIFIED
                    ? -1 : connection.getContentLengthLong();
            if (expected >= 0 && read.length != expected) {
                // HttpURLConnection ends the stream quietly when the server closes the connection early (the JDK's
                // client fails); a body cut short is a failure to retry, never an answer
                throw new IOException("The answer's body was cut short: " + read.length + " of " + expected + " bytes");
            }
            return new Response(status, connection.getHeaderFields(), read);
        }

        @Override
        public void close() {
            deadlines.shutdownNow();
        }
    }

    private static final class Jdk extends S3Http {
        private final List<HttpClient> clients;
        private final AtomicInteger next = new AtomicInteger();

        Jdk(List<HttpClient> clients) {
            this.clients = List.copyOf(clients);
        }

        @Override
        Response send(Request request) throws IOException {
            byte[] body = request.body();
            HttpRequest.BodyPublisher publisher;
            if (body == null) {
                publisher = HttpRequest.BodyPublishers.noBody();
            } else if (body.length == 0) {
                publisher = HttpRequest.BodyPublishers.ofByteArray(body); // fromPublisher takes no length of 0
            } else {
                publisher = HttpRequest.BodyPublishers.fromPublisher(new Slices(body, SLICE_BYTES), body.length);
            }
            HttpRequest.Builder builder = HttpRequest.newBuilder(request.uri()).timeout(request.timeout())
                    .method(request.method(), publisher);
            request.headers().forEach(builder::header);
            try {
                HttpResponse<byte[]> response = clients.get(Math.floorMod(next.getAndIncrement(), clients.size()))
                        .send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
                return new Response(response.statusCode(), response.headers().map(), response.body());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw interrupted(request, e);
            }
        }

        @Override
        public void close() {
            if (SHUTDOWN != null) {
                for (HttpClient client : clients) {
                    try {
                        SHUTDOWN.invoke(client);
                    } catch (Throwable e) { // NOSONAR java:S1181: MethodHandle.invoke declares Throwable
                        // shutting down only frees the client's threads and connections; nothing to report
                    }
                }
            }
        }
    }

    /**
     * A body given to the JDK's client in slices of an array, wrapped and never copied: fewer, larger items through
     * the client's pipeline than its own buffers ({@code jdk.httpclient.bufsize}, 16 KiB), which measured faster. A
     * new subscription starts from the beginning, as a retried request does.
     */
    static final class Slices implements Flow.Publisher<ByteBuffer> {
        private final byte[] content;
        private final int sliceBytes;

        Slices(byte[] content, int sliceBytes) {
            this.content = content;
            this.sliceBytes = sliceBytes;
        }

        @Override
        public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
            subscriber.onSubscribe(new Flow.Subscription() {
                private final AtomicLong demand = new AtomicLong();
                private final AtomicInteger work = new AtomicInteger();
                private volatile boolean cancelled;
                private int offset; // read and written only in drain, which one thread runs at a time
                private boolean completed;

                @Override
                public void request(long n) {
                    if (n <= 0) {
                        cancelled = true;
                        subscriber.onError(new IllegalArgumentException("Requested " + n + " items"));
                        return;
                    }
                    demand.getAndUpdate(d -> d + n < 0 ? Long.MAX_VALUE : d + n);
                    drain();
                }

                @Override
                public void cancel() {
                    cancelled = true;
                }

                private void drain() {
                    if (work.getAndIncrement() != 0) {
                        return; // the thread in drain sees the new demand before it leaves
                    }
                    do {
                        emit();
                    } while (work.decrementAndGet() != 0);
                }

                /** Sends the slices asked for, and completes after the last. */
                private void emit() {
                    while (!cancelled && offset < content.length && demand.get() > 0) {
                        int length = Math.min(sliceBytes, content.length - offset);
                        ByteBuffer slice = ByteBuffer.wrap(content, offset, length).slice();
                        offset += length;
                        demand.decrementAndGet();
                        subscriber.onNext(slice);
                    }
                    if (!cancelled && !completed && offset == content.length) {
                        completed = true;
                        subscriber.onComplete();
                    }
                }
            });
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

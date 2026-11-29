package io.descoped.rawdata.provider.gcs;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.Authenticator;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The HTTP clients of one gcs client, all of one HTTP version, used in turn. The JDK's client keeps one connection per
 * host for HTTP/2 and HTTP/3, so a client's requests are streams on that one connection; several clients give several
 * connections. HTTP/1.1 opens a connection per concurrent request from the client's own pool, so it needs one.
 */
final class GcsHttp implements AutoCloseable {

    /**
     * {@code HttpClient.shutdown()}, on a runtime that has it (Java 21 and later): it starts closing a client without
     * waiting, so its connections and selector thread end once the requests in flight are done. Looked up by name, as
     * HTTP/3 is, so the class files stay Java 17; on Java 17 a client's thread ends when it is collected.
     */
    private static final MethodHandle SHUTDOWN = shutdown();

    /**
     * The values of {@code gcs.http.version}.
     */
    enum Version {
        HTTP_1_1, HTTP_2, HTTP_3;

        /**
         * The JDK's version; HTTP/3 needs a JDK whose client has it (26 and later).
         *
         * @throws IllegalArgumentException if this JDK's client has no such version
         */
        HttpClient.Version jdk(String key) {
            try {
                return HttpClient.Version.valueOf(name());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Configuration '" + key + "' is " + name().toLowerCase(Locale.ROOT)
                        .replace('_', '-') + ", which needs a Java runtime whose HTTP client has it (Java 26 or later);"
                        + " this is Java " + Runtime.version().feature(), e);
            }
        }
    }

    private final List<HttpClient> clients;
    private final boolean owned;
    private final AtomicInteger next = new AtomicInteger();

    private GcsHttp(List<HttpClient> clients, boolean owned) {
        this.clients = List.copyOf(clients);
        this.owned = owned;
    }

    /**
     * One client the caller owns, as the tests give: {@link #close()} leaves it open.
     */
    static GcsHttp of(HttpClient client) {
        return new GcsHttp(List.of(client), false);
    }

    /**
     * Clients of the given version.
     *
     * @param version        the HTTP version the clients prefer; the server may answer with a lower one
     * @param connections    how many clients, at least 1
     * @param connectTimeout the connect timeout of each
     */
    static GcsHttp of(HttpClient.Version version, int connections, Duration connectTimeout) {
        List<HttpClient> clients = new ArrayList<>(connections);
        for (int i = 0; i < connections; i++) {
            clients.add(builder(connectTimeout).version(version).build());
        }
        return new GcsHttp(clients, true);
    }

    /**
     * A builder of the provider's clients: the connect timeout, and the JVM's default {@link Authenticator} for a
     * proxy's credentials, which the JDK's client uses only when given it (it takes the JVM's proxy settings from the
     * default proxy selector by itself).
     *
     * @param connectTimeout the connect timeout
     * @return the builder
     */
    static HttpClient.Builder builder(Duration connectTimeout) {
        HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(connectTimeout);
        Authenticator authenticator = Authenticator.getDefault();
        if (authenticator != null) {
            builder.authenticator(authenticator);
        }
        return builder;
    }

    /**
     * The client for the next request, in turn.
     */
    HttpClient next() {
        return clients.get(Math.floorMod(next.getAndIncrement(), clients.size()));
    }

    /**
     * The first client, which the credentials' token requests use.
     */
    HttpClient first() {
        return clients.get(0);
    }

    int size() {
        return clients.size();
    }

    /**
     * Shuts down the clients this made, without waiting for requests in flight.
     */
    @Override
    public void close() {
        if (owned && SHUTDOWN != null) {
            clients.forEach(GcsHttp::shutdown);
        }
    }

    private static void shutdown(HttpClient client) {
        try {
            SHUTDOWN.invokeExact(client);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) { // NOSONAR: shutdown() declares no checked exception
            throw new IllegalStateException("Shutting down an HTTP client failed", e);
        }
    }

    private static MethodHandle shutdown() {
        try {
            return MethodHandles.publicLookup().findVirtual(HttpClient.class, "shutdown", MethodType.methodType(void.class));
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return null; // Java 17 to 20
        }
    }

    static boolean shutsDown() {
        return SHUTDOWN != null;
    }
}

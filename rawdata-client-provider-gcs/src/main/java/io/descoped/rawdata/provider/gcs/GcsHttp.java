package io.descoped.rawdata.provider.gcs;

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
final class GcsHttp {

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
    private final AtomicInteger next = new AtomicInteger();

    private GcsHttp(List<HttpClient> clients) {
        this.clients = List.copyOf(clients);
    }

    /**
     * One client, as the tests and the credentials use.
     */
    static GcsHttp of(HttpClient client) {
        return new GcsHttp(List.of(client));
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
            clients.add(HttpClient.newBuilder().version(version).connectTimeout(connectTimeout).build());
        }
        return new GcsHttp(clients);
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
}

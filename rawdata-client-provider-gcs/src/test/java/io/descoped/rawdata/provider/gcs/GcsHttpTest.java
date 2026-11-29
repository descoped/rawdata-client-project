package io.descoped.rawdata.provider.gcs;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.net.Authenticator;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GcsHttpTest {

    /**
     * Requests go to the clients in turn, each of the configured version; the first is always the same.
     */
    @Test
    void requestsAreSpreadOverTheClientsInTurn() {
        GcsHttp http = GcsHttp.of(HttpClient.Version.HTTP_2, 3, Duration.ofSeconds(1));
        Map<HttpClient, Integer> used = new IdentityHashMap<>();
        for (int i = 0; i < 9; i++) {
            used.merge(http.next(), 1, Integer::sum);
        }
        assertEquals(3, used.size());
        used.values().forEach(count -> assertEquals(3, count));
        used.keySet().forEach(client -> assertEquals(HttpClient.Version.HTTP_2, client.version()));
        assertSame(http.first(), http.first());
    }

    /**
     * The provider's clients answer a proxy's request for credentials through the JVM's default authenticator, as
     * {@code HttpURLConnection} does.
     */
    @Test
    void theClientsUseTheJvmsAuthenticator() {
        Authenticator before = Authenticator.getDefault();
        Authenticator proxyCredentials = new Authenticator() {
        };
        Authenticator.setDefault(proxyCredentials);
        try {
            GcsHttp http = GcsHttp.of(HttpClient.Version.HTTP_1_1, 2, Duration.ofSeconds(1));
            assertEquals(Optional.of(proxyCredentials), http.first().authenticator());
            assertEquals(Optional.of(proxyCredentials), http.next().authenticator());
            assertEquals(Optional.of(proxyCredentials), GcsClient.defaultHttp().authenticator());
        } finally {
            Authenticator.setDefault(before);
        }
    }

    /**
     * Closing shuts down the clients it made (on Java 21 and later, whose client can), and leaves one it was given
     * open.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void closingShutsDownTheClientsItMadeOnly() throws Exception {
        GcsHttp made = GcsHttp.of(HttpClient.Version.HTTP_1_1, 2, Duration.ofSeconds(1));
        HttpClient given = HttpClient.newHttpClient();
        GcsHttp wrapped = GcsHttp.of(given);
        made.close();
        wrapped.close();
        if (GcsHttp.shutsDown()) {
            Method isTerminated = HttpClient.class.getMethod("isTerminated");
            Method awaitTermination = HttpClient.class.getMethod("awaitTermination", Duration.class);
            assertTrue((Boolean) awaitTermination.invoke(made.first(), Duration.ofSeconds(10)), "shut down");
            assertFalse((Boolean) isTerminated.invoke(given), "the caller's client stays open");
        }
    }
}

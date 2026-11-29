package io.descoped.rawdata.provider.gcs;

import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.IdentityHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class GcsHttpTest {

    /**
     * Requests go to the clients in turn, each of the configured version; the credentials use the first.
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
}

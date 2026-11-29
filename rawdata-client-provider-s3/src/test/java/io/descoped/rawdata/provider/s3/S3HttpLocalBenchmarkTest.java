package io.descoped.rawdata.provider.s3;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.s3.S3Client;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Supplier;

/**
 * The client's own cost, without a network in the way: segment uploads over TLS to SeaweedFS on this machine, through
 * the SDK's url-connection-client and through {@link S3Http} on one and on several JDK clients, interleaved. Only on
 * request ({@code -Drawdata.s3.localbench=true}); it reports and asserts nothing.
 */
@EnabledIfSystemProperty(named = "rawdata.s3.localbench", matches = "true")
class S3HttpLocalBenchmarkTest {

    private static final int SEGMENT = 8 * 1024 * 1024;
    private static final int CONCURRENCY = Integer.getInteger("rawdata.s3.localbench.concurrency", 16);
    private static final int SEGMENTS = 4 * CONCURRENCY;
    private static final int ROUNDS = Integer.getInteger("rawdata.s3.localbench.rounds", 3);

    @Test
    void uploads() throws Exception {
        byte[] content = new byte[SEGMENT];
        new java.util.Random(7).nextBytes(content);
        Duration response = S3AvroStore.responseTimeout(S3Clients.LARGEST_UPLOAD);
        List<Object[]> transports = List.of(
                new Object[]{"url-connection", (Supplier<SdkHttpClient.Builder<?>>) () -> UrlConnectionHttpClient.builder()
                        .tlsTrustManagersProvider(SeaweedFs::trustManagers).socketTimeout(response)},
                new Object[]{"jdk-1-client", (Supplier<SdkHttpClient.Builder<?>>) () -> S3Http.builder(
                        S3Http.of(SeaweedFs.http(HttpClient.Version.HTTP_1_1), 1, response))},
                new Object[]{"jdk-4-clients", (Supplier<SdkHttpClient.Builder<?>>) () -> S3Http.builder(
                        S3Http.of(SeaweedFs.http(HttpClient.Version.HTTP_1_1), 4, response))});
        for (int round = 1; round <= ROUNDS; round++) {
            for (Object[] transport : transports) {
                @SuppressWarnings("unchecked")
                Supplier<SdkHttpClient.Builder<?>> http = (Supplier<SdkHttpClient.Builder<?>>) transport[1];
                try (S3Client s3 = S3Clients.client(SeaweedFs.endpoint(), http.get())) {
                    double mib = upload(s3, content);
                    System.out.printf("LOCALBENCH round=%d transport=%s concurrency=%d segments=%dx8MiB %.1fMiB/s%n",
                            round, transport[0], CONCURRENCY, SEGMENTS, mib);
                }
            }
        }
    }

    private static double upload(S3Client s3, byte[] content) throws Exception {
        String prefix = "localbench-" + UUID.randomUUID() + "/";
        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
        try {
            long start = System.nanoTime();
            List<Future<?>> puts = new ArrayList<>();
            for (int i = 0; i < SEGMENTS; i++) {
                String key = prefix + i;
                puts.add(pool.submit(() -> s3.putObject(put -> put.bucket(SeaweedFs.BUCKET).key(key).ifNoneMatch("*"),
                        RequestBody.fromBytes(content))));
            }
            for (Future<?> put : puts) {
                put.get();
            }
            double seconds = (System.nanoTime() - start) / 1e9;
            return (double) SEGMENTS * SEGMENT / (1024 * 1024) / seconds;
        } finally {
            pool.shutdownNow();
        }
    }
}

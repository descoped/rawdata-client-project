package io.descoped.rawdata.provider.gcs;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Measures the transport against real GCS (design review gcs-3): segment uploads at the upload limiter's concurrency,
 * and a consumer's small range reads while they run, for an HTTP version and a number of HTTP clients. Run only by
 * hand, with {@code -Drawdata.gcs.bench=true}, the live tests' bucket ({@code -Drawdata.gcs.live.bucket}) and a
 * service account key ({@code -Drawdata.gcs.live.key-file}), or without a key on Compute Engine or Cloud Run, as
 * its service account; {@code -Drawdata.gcs.bench.version} (HTTP_1_1, HTTP_2, or HTTP_3 on a JDK that has it),
 * {@code .clients}, {@code .segments}, {@code .segment-mib} and {@code .concurrency} choose the run. It writes under {@code rawdata-client-test/bench-<uuid>/} and deletes what it
 * wrote.
 */
@EnabledIfSystemProperty(named = "rawdata.gcs.bench", matches = "true")
class GcsTransportBenchmarkTest {

    /** Requests of the sequential phase, of each kind. */
    private static final int SEQUENTIAL = 30;

    @Test
    @SuppressWarnings("java:S2699") // a benchmark: it reports, it asserts nothing
    void uploadsAndRangeReads() throws Exception {
        String bucket = System.getProperty("rawdata.gcs.live.bucket");
        String keyFile = System.getProperty("rawdata.gcs.live.key-file"); // none: the metadata server's service account
        HttpClient.Version version = HttpClient.Version.valueOf(System.getProperty("rawdata.gcs.bench.version", "HTTP_2"));
        int clients = Integer.getInteger("rawdata.gcs.bench.clients", 1);
        int segments = Integer.getInteger("rawdata.gcs.bench.segments", 16);
        int segmentBytes = Integer.getInteger("rawdata.gcs.bench.segment-mib", 4) << 20;
        int concurrency = Integer.getInteger("rawdata.gcs.bench.concurrency", 16);
        String prefix = "rawdata-client-test/bench-" + UUID.randomUUID() + "/";

        List<HttpClient> https = new ArrayList<>();
        List<GcsClient> gcs = new ArrayList<>();
        for (int i = 0; i < clients; i++) {
            HttpClient http = HttpClient.newBuilder().version(version).connectTimeout(Duration.ofSeconds(10)).build();
            https.add(http);
            GcsCredentials credentials = keyFile != null ? GcsCredentials.fromFile(Path.of(keyFile), http)
                    : GcsCredentials.computeEngine(System.getenv(), http);
            gcs.add(new GcsClient(http, GcsClient.DEFAULT_ENDPOINT, credentials));
        }
        String negotiated = negotiated(https.get(0));
        GcsAvroStore reads = new GcsAvroStore(gcs.get(0), bucket, prefix);
        byte[] seed = content(segmentBytes, -1);
        reads.create("read", 0, seed); // the object the consumer reads while the uploads run
        String readObject = prefix + "read/segments/0000000000000000000.avro";
        long generation = gcs.get(0).generation(bucket, readObject).orElseThrow();

        // one request after another, as a consumer reads and a producer that closes after each publish uploads: the
        // latency of a request, which throughput under load does not show; requests go to the clients in turn
        List<Long> sequentialReads = new ArrayList<>();
        List<Long> sequentialUploads = new ArrayList<>();
        for (int i = 0; i < SEQUENTIAL; i++) {
            long start = System.nanoTime();
            gcs.get(i % clients).info(bucket, readObject);
            sequentialReads.add(System.nanoTime() - start);
            GcsAvroStore store = new GcsAvroStore(gcs.get(i % clients), bucket, prefix);
            start = System.nanoTime();
            store.create("small", i, content(4 << 10, i));
            sequentialUploads.add(System.nanoTime() - start);
        }
        sequentialReads.sort(null);
        sequentialUploads.sort(null);
        String sequential = String.format(Locale.ROOT, "sequential-info-p50=%.0fms sequential-small-upload-p50=%.0fms",
                millis(sequentialReads, 0.5), millis(sequentialUploads, 0.5));

        ExecutorService pool = Executors.newFixedThreadPool(concurrency + 1);
        AtomicBoolean uploading = new AtomicBoolean(true);
        List<Long> readNanos = Collections.synchronizedList(new ArrayList<>());
        try { // NOSONAR java:S2093: an ExecutorService is AutoCloseable from Java 19 only, and the baseline is 17
            Future<?> reader = pool.submit(() -> {
                while (uploading.get()) {
                    long start = System.nanoTime();
                    gcs.get(0).downloadRange(bucket, readObject, generation, 0, 64 << 10);
                    readNanos.add(System.nanoTime() - start);
                }
                return null;
            });
            long start = System.nanoTime();
            List<Future<?>> uploads = new ArrayList<>();
            for (int i = 0; i < segments; i++) {
                int segment = i;
                GcsAvroStore store = new GcsAvroStore(gcs.get(i % clients), bucket, prefix);
                uploads.add(pool.submit(() -> store.create("upload", segment, content(segmentBytes, segment))));
            }
            for (Future<?> upload : uploads) {
                upload.get(10, TimeUnit.MINUTES);
            }
            long elapsed = System.nanoTime() - start;
            uploading.set(false);
            reader.get(1, TimeUnit.MINUTES);
            report(version, negotiated, clients, segments, segmentBytes, concurrency, elapsed, readNanos, sequential);
        } finally {
            uploading.set(false);
            pool.shutdownNow();
            for (String object : gcs.get(0).list(bucket, prefix)) {
                gcs.get(0).delete(bucket, object);
            }
        }
    }

    /**
     * The protocol the client ends up with: the last of a few requests, as HTTP/3 may start on HTTP/2 and switch
     * once the server advertises it (Alt-Svc).
     */
    private static String negotiated(HttpClient http) throws IOException, InterruptedException {
        List<String> seen = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            HttpResponse<Void> response = http.send(HttpRequest.newBuilder(URI.create(GcsClient.DEFAULT_ENDPOINT
                    + "/storage/v1/b/rawdata-no-such-bucket")).GET().build(), HttpResponse.BodyHandlers.discarding());
            seen.add(response.version().name());
        }
        return String.join(",", seen);
    }

    private static byte[] content(int bytes, int segment) {
        byte[] content = new byte[bytes];
        new SplittableRandom(segment).nextBytes(content);
        return content;
    }

    @SuppressWarnings("java:S106") // a benchmark run by hand reports on the console
    private static void report(HttpClient.Version version, String negotiated, int clients, int segments, int segmentBytes,
                               int concurrency, long elapsedNanos, List<Long> readNanos, String sequential) {
        double seconds = elapsedNanos / 1e9;
        double mib = (double) segments * segmentBytes / (1 << 20);
        List<Long> sorted = new ArrayList<>(readNanos);
        sorted.sort(null);
        System.out.printf(Locale.ROOT, "BENCH java=%s version=%s negotiated=%s clients=%d segments=%dx%dMiB concurrency=%d"
                        + " %s upload=%.1fs %.1fMiB/s reads=%d read-p50=%.0fms read-p95=%.0fms read-max=%.0fms%n",
                Runtime.version().feature(), version, negotiated, clients, segments, segmentBytes >> 20, concurrency,
                sequential, seconds, mib / seconds, sorted.size(), millis(sorted, 0.5), millis(sorted, 0.95), millis(sorted, 1.0));
    }

    private static double millis(List<Long> sorted, double quantile) {
        if (sorted.isEmpty()) {
            return Double.NaN;
        }
        int index = Math.min(sorted.size() - 1, (int) Math.ceil(quantile * sorted.size()) - 1);
        return sorted.get(Math.max(0, index)) / 1e6;
    }
}

package io.descoped.rawdata.provider.s3;

import io.descoped.rawdata.provider.avro.AvroStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Measures the transport against real Amazon S3, as {@code GcsTransportBenchmarkTest} does for GCS: segment uploads at
 * a given concurrency, the throttling S3 reports while they run, and a consumer's small range reads meanwhile. It
 * uses the provider's own S3 client ({@link S3RawdataClientInitializer#clientBuilder}): retries, timeouts and the
 * throttling interceptor. Run only by hand, with {@code -Drawdata.s3.bench=true} and the live tests' bucket and region
 * ({@code -Drawdata.s3.live.bucket}, {@code -Drawdata.s3.live.region}; {@code descoped-rawdata-test} in
 * {@code eu-north-1} by default), with credentials from the SDK's default chain. {@code -Drawdata.s3.bench.segments},
 * {@code .segment-mib} and {@code .concurrency} choose the run. It writes under
 * {@code rawdata-client-test/bench-<uuid>/} and deletes what it wrote.
 */
@EnabledIfSystemProperty(named = "rawdata.s3.bench", matches = "true")
class S3TransportBenchmarkTest {

    /** Requests of the sequential phase, of each kind. */
    private static final int SEQUENTIAL = 30;

    @Test
    @SuppressWarnings("java:S2699") // a benchmark: it reports, it asserts nothing
    void uploadsAndRangeReads() throws Exception {
        String bucket = System.getProperty("rawdata.s3.live.bucket", "descoped-rawdata-test");
        String region = System.getProperty("rawdata.s3.live.region", "eu-north-1");
        int segments = Integer.getInteger("rawdata.s3.bench.segments", 16);
        int segmentBytes = Integer.getInteger("rawdata.s3.bench.segment-mib", 4) << 20;
        int concurrency = Integer.getInteger("rawdata.s3.bench.concurrency", 16);
        String prefix = "rawdata-client-test/bench-" + UUID.randomUUID() + "/";

        Map<String, String> configuration = new HashMap<>();
        configuration.put(S3RawdataClientInitializer.BUCKET, bucket);
        configuration.put(S3RawdataClientInitializer.REGION, region);
        S3Throttling throttling = new S3Throttling();
        AtomicInteger throttled = new AtomicInteger();
        try (S3Client s3 = S3RawdataClientInitializer.clientBuilder(configuration, segmentBytes,
                S3RawdataClientInitializer.credentials(configuration), throttling).build()) {
            S3AvroStore store = new S3AvroStore(s3, bucket, prefix, null, null, null, throttling);
            store.onThrottled(throttled::incrementAndGet);
            try {
                run(store, region, segments, segmentBytes, concurrency, throttled);
            } finally {
                for (S3Object object : s3.listObjectsV2Paginator(list -> list.bucket(bucket).prefix(prefix)).contents()) {
                    s3.deleteObject(delete -> delete.bucket(bucket).key(object.key()));
                }
            }
        }
    }

    private static void run(S3AvroStore store, String region, int segments, int segmentBytes, int concurrency,
                            AtomicInteger throttled) throws Exception {
        store.create("read", 0, content(segmentBytes, -1)); // the object the consumer reads while the uploads run

        // one request after another, as a consumer looks for its next segment and a producer that closes after each
        // publish uploads: the latency of a request, which throughput under load does not show
        List<Long> sequentialLookups = new ArrayList<>();
        List<Long> sequentialUploads = new ArrayList<>();
        for (int i = 0; i < SEQUENTIAL; i++) {
            long start = System.nanoTime();
            store.exists("read", 0);
            sequentialLookups.add(System.nanoTime() - start);
            start = System.nanoTime();
            store.create("small", i, content(4 << 10, i));
            sequentialUploads.add(System.nanoTime() - start);
        }
        sequentialLookups.sort(null);
        sequentialUploads.sort(null);
        String sequential = String.format(Locale.ROOT, "sequential-head-p50=%.0fms sequential-small-upload-p50=%.0fms",
                millis(sequentialLookups, 0.5), millis(sequentialUploads, 0.5));

        AvroStore.Segment read = store.open("read", 0).orElseThrow();
        throttled.set(0);
        ExecutorService pool = Executors.newFixedThreadPool(concurrency + 1);
        AtomicBoolean uploading = new AtomicBoolean(true);
        List<Long> readNanos = Collections.synchronizedList(new ArrayList<>());
        try { // NOSONAR java:S2093: an ExecutorService is AutoCloseable from Java 19 only, and the baseline is 17
            Future<?> reader = pool.submit(() -> {
                while (uploading.get()) {
                    long start = System.nanoTime();
                    read.read(0, 64 << 10);
                    readNanos.add(System.nanoTime() - start);
                }
                return null;
            });
            long start = System.nanoTime();
            List<Future<?>> uploads = new ArrayList<>();
            for (int i = 0; i < segments; i++) {
                int segment = i;
                uploads.add(pool.submit(() -> store.create("upload", segment, content(segmentBytes, segment))));
            }
            for (Future<?> upload : uploads) {
                upload.get(10, TimeUnit.MINUTES);
            }
            long elapsed = System.nanoTime() - start;
            uploading.set(false);
            reader.get(1, TimeUnit.MINUTES);
            report(region, segments, segmentBytes, concurrency, elapsed, throttled.get(), readNanos, sequential);
        } finally {
            uploading.set(false);
            pool.shutdownNow();
        }
    }

    private static byte[] content(int bytes, int segment) {
        byte[] content = new byte[bytes];
        new SplittableRandom(segment).nextBytes(content);
        return content;
    }

    @SuppressWarnings("java:S106") // a benchmark run by hand reports on the console
    private static void report(String region, int segments, int segmentBytes, int concurrency, long elapsedNanos,
                               int throttled, List<Long> readNanos, String sequential) {
        double seconds = elapsedNanos / 1e9;
        double mib = (double) segments * segmentBytes / (1 << 20);
        List<Long> sorted = new ArrayList<>(readNanos);
        sorted.sort(null);
        System.out.printf(Locale.ROOT, "BENCH java=%s region=%s segments=%dx%dMiB concurrency=%d %s upload=%.1fs"
                        + " %.1fMiB/s throttled=%d reads=%d read-p50=%.0fms read-p95=%.0fms read-max=%.0fms%n",
                Runtime.version().feature(), region, segments, segmentBytes >> 20, concurrency, sequential, seconds,
                mib / seconds, throttled, sorted.size(), millis(sorted, 0.5), millis(sorted, 0.95), millis(sorted, 1.0));
    }

    private static double millis(List<Long> sorted, double quantile) {
        if (sorted.isEmpty()) {
            return Double.NaN;
        }
        int index = Math.min(sorted.size() - 1, (int) Math.ceil(quantile * sorted.size()) - 1);
        return sorted.get(Math.max(0, index)) / 1e6;
    }
}

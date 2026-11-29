package io.descoped.rawdata.provider.s3;

import io.descoped.rawdata.provider.avro.AvroStore;
import io.descoped.rawdata.api.spi.RawdataLimits;
import io.descoped.rawdata.provider.avro.AvroUploadWindow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.utils.SdkAutoCloseable;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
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
 * {@code eu-north-1} by default), with credentials from the SDK's default chain. {@code -Drawdata.s3.bench.concurrency}
 * (16 by default), {@code .segments} (4 times the concurrency by default, so the uploads run in waves and the slowest
 * one does not decide the figure; fewer segments than the concurrency run fewer at once) and {@code .segment-mib} (4)
 * choose the run. It writes under {@code rawdata-client-test/bench-<uuid>/} and deletes what it wrote.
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
        int concurrency = Integer.getInteger("rawdata.s3.bench.concurrency", 16);
        int segments = Integer.getInteger("rawdata.s3.bench.segments", 4 * concurrency);
        int segmentBytes = Integer.getInteger("rawdata.s3.bench.segment-mib", 4) << 20;
        String prefix = "rawdata-client-test/bench-" + UUID.randomUUID() + "/";

        Map<String, String> configuration = new HashMap<>();
        configuration.put(S3RawdataClientInitializer.BUCKET, bucket);
        configuration.put(S3RawdataClientInitializer.REGION, region);
        // only for the window's size below, as the provider reads it; the benchmark buffers nothing on disk
        configuration.put(AvroUploadWindow.LOCAL_TEMP_FOLDER, System.getProperty("java.io.tmpdir"));
        // the provider's HTTP keys, from -Drawdata.s3.bench.http.version and .http.connections
        for (String key : List.of(S3RawdataClientInitializer.HTTP_VERSION, S3RawdataClientInitializer.HTTP_CONNECTIONS)) {
            String value = System.getProperty("rawdata.s3.bench." + key.substring("s3.".length()));
            if (value != null) {
                configuration.put(key, value);
            }
        }
        S3Http.Settings http = S3RawdataClientInitializer.httpSettings(configuration);
        S3Throttling throttling = new S3Throttling();
        AtomicInteger throttled = new AtomicInteger();
        // the provider's own response timeout: a window and the largest publish that closes it
        long largestUpload = AvroUploadWindow.of(configuration).maxBytes() + RawdataLimits.of(configuration).maxPublishBytes();
        AwsCredentialsProvider credentials = S3RawdataClientInitializer.credentialsProvider(configuration);
        try (S3Client s3 = S3RawdataClientInitializer.clientBuilder(configuration, largestUpload, credentials, throttling).build()) {
            S3AvroStore store = new S3AvroStore(s3, bucket, prefix, null, null, null, throttling);
            store.onThrottled(throttled::incrementAndGet);
            Throwable failure = null;
            try {
                run(store, region, http, segments, segmentBytes, concurrency, throttled);
            } catch (Exception | Error e) { // NOSONAR java:S1181: kept as the first failure, the cleanup's added to it
                failure = e;
                throw e;
            } finally {
                remove(s3, bucket, prefix, failure);
            }
        } finally {
            if (credentials instanceof SdkAutoCloseable closeable) {
                closeable.close(); // the SDK does not close a provider it is given
            }
        }
    }

    /**
     * Deletes what the run wrote; a failure here is added to the run's own failure, if it had one, not put in its place.
     */
    private static void remove(S3Client s3, String bucket, String prefix, Throwable failure) {
        try {
            for (S3Object object : s3.listObjectsV2Paginator(list -> list.bucket(bucket).prefix(prefix)).contents()) {
                s3.deleteObject(delete -> delete.bucket(bucket).key(object.key()));
            }
        } catch (RuntimeException e) {
            if (failure == null) {
                throw e;
            }
            failure.addSuppressed(e);
        }
    }

    private static void run(S3AvroStore store, String region, S3Http.Settings http, int segments, int segmentBytes, int concurrency,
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
            report(region, http, segments, segmentBytes, concurrency, elapsed, throttled.get(), readNanos, sequential);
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
    private static void report(String region, S3Http.Settings http, int segments, int segmentBytes, int concurrency,
                               long elapsedNanos, int throttled, List<Long> readNanos, String sequential) {
        double seconds = elapsedNanos / 1e9;
        double mib = (double) segments * segmentBytes / (1 << 20);
        List<Long> sorted = new ArrayList<>(readNanos);
        sorted.sort(null);
        System.out.printf(Locale.ROOT, "BENCH java=%s region=%s http=%s/%d segments=%dx%dMiB concurrency=%d in-flight=%d %s upload=%.1fs"
                        + " %.1fMiB/s throttled=%d reads=%d read-p50=%.0fms read-p95=%.0fms read-max=%.0fms%n",
                Runtime.version().feature(), region, http.version(), http.connections(), segments, segmentBytes >> 20, concurrency, Math.min(segments, concurrency),
                sequential, seconds,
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

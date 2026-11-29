package io.descoped.rawdata.provider.s3;

import software.amazon.awssdk.core.SdkRequest;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.core.metrics.CoreMetric;
import software.amazon.awssdk.metrics.MetricCollection;
import software.amazon.awssdk.metrics.MetricPublisher;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Tells the Avro engine when S3 throttles a segment upload, so it lowers how many uploads run at once, on every attempt
 * the SDK makes, also one a retry then saves, as gcs reports. As an interceptor it sees each attempt's response: 503
 * (S3's {@code SlowDown}) and 429. As the metric publisher of segment puts it sees each attempt's error type, after the
 * call: an attempt that hit its configured timeout ({@code ConfiguredTimeout}) counts too, as a request timeout does
 * in gcs; an I/O failure does not, in either. The socket timeout is longer than any segment's attempt timeout
 * ({@link S3AvroStore#socketTimeout}), so a stalled attempt always ends as {@code ConfiguredTimeout}. Only segment puts count (the store sends them, and only them, with
 * {@code If-None-Match: *}, and only they carry {@link #timeouts()}): a read or a metadata write says nothing about the
 * bucket's upload capacity.
 */
final class S3Throttling implements ExecutionInterceptor {

    /** The error type the SDK gives an attempt that hit its configured timeout. */
    static final String CONFIGURED_TIMEOUT = "ConfiguredTimeout";

    private static final int TOO_MANY_REQUESTS = 429;
    private static final int SERVICE_UNAVAILABLE = 503;

    private final AtomicReference<Runnable> listener = new AtomicReference<>(() -> { });
    private final MetricPublisher timeouts = new MetricPublisher() {
        @Override
        public void publish(MetricCollection call) {
            reportTimeouts(call);
        }

        @Override
        public void close() {
            // nothing is held
        }
    };

    void onThrottled(Runnable listener) {
        this.listener.set(listener);
    }

    @Override
    public void afterTransmission(Context.AfterTransmission context, ExecutionAttributes attributes) {
        int status = context.httpResponse().statusCode();
        if (isSegmentUpload(context.request()) && (status == SERVICE_UNAVAILABLE || status == TOO_MANY_REQUESTS)) {
            listener.get().run();
        }
    }

    /**
     * The metric publisher of segment puts, which reports each attempt that timed out. It holds nothing, so it needs
     * no closing.
     */
    MetricPublisher timeouts() {
        return timeouts;
    }

    /**
     * The metrics of one segment put: each attempt that timed out is reported. The SDK publishes them once per put,
     * when it ends, on the calling thread, whether it succeeded or failed; so a timed-out attempt is reported when its
     * put ends, not when it timed out, as in gcs. That makes no difference to the engine's limiter.
     */
    private void reportTimeouts(MetricCollection call) {
        call.children().forEach(attempt -> attempt.metricValues(CoreMetric.ERROR_TYPE).forEach(type -> {
            if (CONFIGURED_TIMEOUT.equals(type)) {
                listener.get().run();
            }
        }));
    }

    private static boolean isSegmentUpload(SdkRequest request) {
        return request instanceof PutObjectRequest put && "*".equals(put.ifNoneMatch());
    }
}

package io.descoped.rawdata.provider.s3;

import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.api.RawdataException;
import io.descoped.rawdata.api.RawdataClientInitializer;
import io.descoped.rawdata.api.spi.RawdataLimits;
import io.descoped.rawdata.provider.avro.AvroConfiguration;
import io.descoped.rawdata.provider.avro.AvroRawdataClient;
import io.descoped.rawdata.provider.avro.AvroUploadWindow;
import io.descoped.service.provider.api.ProviderName;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.ProfileCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.retries.api.BackoffStrategy;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;
import software.amazon.awssdk.utils.SdkAutoCloseable;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * The {@code s3} provider: topics as Avro files in an Amazon S3 bucket, through the AWS SDK for Java 2.
 * <p>
 * Configuration:
 * <ul>
 *     <li>{@code s3.bucket-name}: the bucket (required).</li>
 *     <li>{@code s3.prefix}: a folder in the bucket for the topics, for example {@code rawdata/} (default none), at most
 *     {@link AvroConfiguration#MAX_PREFIX_BYTES} bytes.</li>
 *     <li>{@code s3.region}: the bucket's region (default: the SDK's region chain: {@code AWS_REGION}, the profile,
 *     the instance metadata).</li>
 *     <li>{@code s3.credentials}: {@code default} (default: the SDK's credentials chain: environment, system
 *     properties, web identity, the profile in {@code AWS_PROFILE}, SSO, container and instance credentials),
 *     {@code profile} (the profile in {@code s3.profile}), {@code static} ({@code s3.access-key-id} and
 *     {@code s3.secret-access-key}) or {@code anonymous}.</li>
 *     <li>{@code s3.endpoint}: another endpoint than AWS's, for an S3-compatible store or an emulator.</li>
 *     <li>{@code s3.path-style-access}: {@code true} for path-style requests (default: true for a bucket name with
 *     dots, which virtual-hosted HTTPS cannot serve, else false).</li>
 *     <li>{@code s3.sse}: server-side encryption to ask for, {@code AES256} or {@code aws:kms} (default: the
 *     bucket's default encryption), and {@code s3.sse-kms-key-id} for {@code aws:kms}.</li>
 *     <li>{@code s3.listing.min-interval-seconds}: how often a waiting consumer looks for new messages, in seconds
 *     (default 1; 0 looks as often as a receive asks).</li>
 *     <li>{@code s3.http.version}: {@code http-1-1} (default), {@code http-2} or {@code http-3} (a Java 26 or later
 *     runtime); AWS S3 answers in HTTP/1.1 whatever is asked, an S3-compatible store may speak HTTP/2.</li>
 *     <li>{@code s3.http.connections}: how many HTTP clients, each with its own connection for HTTP/2 and HTTP/3, the
 *     provider uses in turn (default 8 for {@code http-2}, else 1; at most 64).</li>
 * </ul>
 * <p>
 * Producers buffer on a local disk and upload one Avro file per window, configured with the keys of
 * {@link AvroUploadWindow}: {@code local-temp-folder} (required), {@code avro-file.max.seconds},
 * {@code avro-file.max.bytes}, {@code avro-file.sync.interval}, {@code avro-file.max.pending-uploads},
 * {@code avro-file.close-timeout-seconds} and {@code avro-file.upload.max-concurrency}. A message is visible to
 * consumers once its window is uploaded.
 * <p>
 * A metadata key is at most {@link io.descoped.rawdata.api.RawdataMetadataClient#MAX_KEY_BYTES} bytes in UTF-8, as in
 * every provider; the prefix is limited so that such a key always fits in the 1024-byte object name.
 */
@ProviderName("s3")
public final class S3RawdataClientInitializer implements RawdataClientInitializer {

    static final String BUCKET = "s3.bucket-name";
    static final String PREFIX = "s3.prefix";
    static final String REGION = "s3.region";
    static final String CREDENTIALS = "s3.credentials";
    static final String PROFILE = "s3.profile";
    static final String ACCESS_KEY_ID = "s3.access-key-id";
    static final String SECRET_ACCESS_KEY = "s3.secret-access-key";
    static final String ENDPOINT = "s3.endpoint";
    static final String PATH_STYLE = "s3.path-style-access";
    static final String SSE = "s3.sse";
    static final String SSE_KMS_KEY_ID = "s3.sse-kms-key-id";
    static final String POLL_INTERVAL = "s3.listing.min-interval-seconds";
    static final String HTTP_VERSION = "s3.http.version";
    static final String HTTP_CONNECTIONS = "s3.http.connections";

    /** The HTTP version by default, as in gcs. */
    static final S3Http.Version DEFAULT_HTTP_VERSION = S3Http.Version.HTTP_1_1;

    /** The connections of HTTP/2 by default, as in gcs: the JDK's client keeps one per host and client. */
    static final int DEFAULT_HTTP2_CONNECTIONS = 8;

    /** The most HTTP clients of one s3 client: each holds its own connections and selector thread. */
    static final int MAX_HTTP_CONNECTIONS = 64;

    private static final Duration FIRST_BACKOFF = Duration.ofMillis(200);
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(5);

    /**
     * Creates the initializer; called by the service loader.
     */
    public S3RawdataClientInitializer() {
        // nothing to set up; the configuration comes with initialize
    }

    /**
     * The required configuration keys.
     *
     * @return the bucket and local temp folder keys
     */
    @Override
    public Set<String> configurationKeys() {
        return Set.of(BUCKET, AvroUploadWindow.LOCAL_TEMP_FOLDER);
    }

    @Override
    public RawdataClient initialize(Map<String, String> configuration) {
        RawdataLimits limits = RawdataLimits.of(configuration);
        String bucket = AvroConfiguration.required(configuration, BUCKET);
        String prefix = AvroConfiguration.prefix(configuration, PREFIX);
        long pollInterval = AvroConfiguration.pollIntervalMillis(configuration, POLL_INTERVAL, 1);
        AvroUploadWindow window = AvroUploadWindow.of(configuration);
        ServerSideEncryption encryption = encryption(configuration);
        String kmsKeyId = AvroConfiguration.optional(configuration, SSE_KMS_KEY_ID, null);
        if (kmsKeyId != null && encryption != ServerSideEncryption.AWS_KMS) {
            throw new IllegalArgumentException("Configuration '" + SSE_KMS_KEY_ID + "' needs '" + SSE + "' aws:kms");
        }
        AwsCredentialsProvider credentials = credentialsProvider(configuration);
        S3Throttling throttling = new S3Throttling();
        SdkAutoCloseable closeable = credentials instanceof SdkAutoCloseable sdkCloseable ? sdkCloseable : null;
        S3Client s3;
        try {
            // a window closes once it reaches its size, so it exceeds it by at most its last publish
            s3 = clientBuilder(configuration, window.maxBytes() + limits.maxPublishBytes(), credentials, throttling).build();
        } catch (RuntimeException e) {
            if (closeable != null) {
                closeable.close(); // the SDK does not close a credentials provider it was given
            }
            if (e instanceof IllegalArgumentException) {
                throw e;
            }
            // no region anywhere, a credentials file that cannot be read: the provider cannot start
            throw new RawdataException("Starting the s3 client failed (set '" + REGION + "' if no region is found): "
                    + e.getMessage(), e);
        }
        return new AvroRawdataClient(new S3AvroStore(s3, bucket, prefix, encryption, kmsKeyId, closeable, throttling), window, limits, pollInterval);
    }

    /**
     * The S3 client the provider uses, before it is built: the JDK's HTTP client ({@link S3Http}) of
     * {@code s3.http.version} and {@code s3.http.connections}, with a response timeout that outlasts the largest
     * segment's upload, the retry strategy, the attempt timeout, the throttling interceptor, the region, the
     * endpoint and the addressing style the configuration gives. The provider and the transport benchmark build it
     * here, so the benchmark measures what the provider runs.
     *
     * @param configuration the provider's configuration
     * @param largestUpload the largest object one request uploads, in bytes
     * @param credentials   the credentials, which the caller closes
     * @param throttling    the interceptor that reports throttling of segment uploads
     * @return the builder, configured
     */
    static S3ClientBuilder clientBuilder(Map<String, String> configuration, long largestUpload,
                                         AwsCredentialsProvider credentials, S3Throttling throttling) {
        S3Http.Settings http = httpSettings(configuration);
        return clientBuilder(configuration, S3Http.builder(http.version(), http.connections(),
                S3AvroStore.responseTimeout(largestUpload)), credentials, throttling);
    }

    /**
     * The HTTP version and number of clients of {@code s3.http.version} and {@code s3.http.connections}.
     *
     * @throws IllegalArgumentException if a value is invalid, too large, or a version this runtime has not
     */
    static S3Http.Settings httpSettings(Map<String, String> configuration) {
        S3Http.Version version = AvroConfiguration.enumValue(configuration, HTTP_VERSION, S3Http.Version.class,
                DEFAULT_HTTP_VERSION);
        HttpClient.Version jdk = version.jdk(HTTP_VERSION);
        long connections = AvroConfiguration.positive(configuration, HTTP_CONNECTIONS,
                version == S3Http.Version.HTTP_2 ? DEFAULT_HTTP2_CONNECTIONS : 1);
        if (connections > MAX_HTTP_CONNECTIONS) {
            throw new IllegalArgumentException("Configuration '" + HTTP_CONNECTIONS + "' is at most "
                    + MAX_HTTP_CONNECTIONS + ": " + connections);
        }
        return new S3Http.Settings(jdk, (int) connections);
    }

    /**
     * As {@link #clientBuilder(Map, long, AwsCredentialsProvider, S3Throttling)}, on the given HTTP client, which the
     * S3 client owns and closes; the tests give one that trusts their own certificate.
     */
    static S3ClientBuilder clientBuilder(Map<String, String> configuration, SdkHttpClient.Builder<?> http,
                                         AwsCredentialsProvider credentials, S3Throttling throttling) {
        S3ClientBuilder builder = S3Client.builder()
                .httpClientBuilder(http)
                .credentialsProvider(credentials)
                .overrideConfiguration(override -> override.retryStrategy(retryStrategy(AvroConfiguration.retryMaxSeconds(configuration)))
                        .apiCallAttemptTimeout(S3AvroStore.MIN_ATTEMPT_TIMEOUT)
                        .addExecutionInterceptor(throttling))
                .forcePathStyle(pathStyle(configuration, AvroConfiguration.required(configuration, BUCKET)));
        String region = AvroConfiguration.optional(configuration, REGION, null);
        if (region != null) {
            builder.region(Region.of(region));
        }
        String endpoint = AvroConfiguration.optional(configuration, ENDPOINT, null);
        if (endpoint != null) {
            builder.endpointOverride(endpoint(endpoint));
        }
        return builder;
    }

    private static URI endpoint(String value) {
        try {
            URI uri = new URI(value);
            if (uri.getScheme() == null || uri.getHost() == null) {
                throw new URISyntaxException(value, "needs a scheme and a host, such as https://s3.example.com");
            }
            return uri;
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Configuration '" + ENDPOINT + "' is not a URI: " + e.getMessage(), e);
        }
    }

    private static boolean pathStyle(Map<String, String> configuration, String bucket) {
        String value = AvroConfiguration.optional(configuration, PATH_STYLE, String.valueOf(bucket.contains(".")));
        if (!value.equals("true") && !value.equals("false")) {
            throw new IllegalArgumentException("Configuration '" + PATH_STYLE + "' must be true or false: " + value);
        }
        return Boolean.parseBoolean(value);
    }

    /**
     * The SDK's standard retries (throttling, 5xx and I/O errors), with gcs's backoff (200 ms doubling to 5 s, half
     * jitter) and as many attempts as fit the retry budget, and without the SDK's circuit breaker: its token bucket
     * would stop retrying for the whole client after a burst of failures, without a word. The engine's breaker
     * ({@code avro-file.upload.circuit-breaker.*}) is the one that holds uploads back, the same in every provider.
     *
     * @param retrySeconds the budget: the waits between a request's attempts add up to at most this
     */
    static StandardRetryStrategy retryStrategy(long retrySeconds) {
        return AwsRetryStrategy.standardRetryStrategy().toBuilder()
                .maxAttempts(maxAttempts(retrySeconds))
                .backoffStrategy(BackoffStrategy.exponentialDelayHalfJitter(FIRST_BACKOFF, MAX_BACKOFF))
                .throttlingBackoffStrategy(BackoffStrategy.exponentialDelayHalfJitter(FIRST_BACKOFF, MAX_BACKOFF))
                .circuitBreakerEnabled(false)
                .build();
    }

    /**
     * The attempts whose longest waits between them add up to at most the budget.
     */
    static int maxAttempts(long retrySeconds) {
        long budget = TimeUnit.SECONDS.toMillis(retrySeconds);
        long waited = 0;
        int attempts = 1;
        for (int retry = 1; ; retry++) {
            long ceiling = Math.min(MAX_BACKOFF.toMillis(), FIRST_BACKOFF.toMillis() << Math.min(retry - 1, 20));
            if (waited + ceiling > budget) {
                return attempts;
            }
            waited += ceiling;
            attempts++;
        }
    }

    private static ServerSideEncryption encryption(Map<String, String> configuration) {
        String value = AvroConfiguration.optional(configuration, SSE, null);
        if (value == null) {
            return null;
        }
        return switch (value) {
            case "AES256" -> ServerSideEncryption.AES256;
            case "aws:kms" -> ServerSideEncryption.AWS_KMS;
            default -> throw new IllegalArgumentException("Configuration '" + SSE + "' must be AES256 or aws:kms: " + value);
        };
    }

    /**
     * The credentials the configuration names ({@code s3.credentials}: the SDK's default chain, a profile, static
     * keys or anonymous). The caller closes it if it is {@link SdkAutoCloseable}: the SDK does not close a provider it
     * is given.
     *
     * @return the provider
     */
    static AwsCredentialsProvider credentialsProvider(Map<String, String> configuration) {
        String kind = AvroConfiguration.optional(configuration, CREDENTIALS, "default");
        return switch (kind) {
            case "default" -> DefaultCredentialsProvider.builder().build();
            case "profile" -> ProfileCredentialsProvider.builder().profileName(AvroConfiguration.required(configuration, PROFILE)).build();
            case "static" -> StaticCredentialsProvider.create(AwsBasicCredentials.create(
                    AvroConfiguration.required(configuration, ACCESS_KEY_ID),
                    AvroConfiguration.required(configuration, SECRET_ACCESS_KEY)));
            case "anonymous" -> AnonymousCredentialsProvider.create();
            default -> throw new IllegalArgumentException("Configuration '" + CREDENTIALS
                    + "' must be default, profile, static or anonymous: " + kind);
        };
    }
}

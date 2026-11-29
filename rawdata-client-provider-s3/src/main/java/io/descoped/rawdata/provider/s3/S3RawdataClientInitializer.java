package io.descoped.rawdata.provider.s3;

import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.api.RawdataClientInitializer;
import io.descoped.rawdata.api.RawdataException;
import io.descoped.rawdata.api.spi.RawdataLimits;
import io.descoped.rawdata.provider.avro.AvroConfiguration;
import io.descoped.rawdata.provider.avro.AvroRawdataClient;
import io.descoped.rawdata.provider.avro.AvroUploadWindow;
import io.descoped.service.provider.api.ProviderName;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * The {@code s3} provider: topics as Avro files in an Amazon S3 bucket (or an S3-compatible store), through the S3
 * REST API with no SDK: SigV4 signing, AWS's credential sources and the region chain done in-house, on the JDK's
 * HTTP clients.
 * <p>
 * Configuration:
 * <ul>
 *     <li>{@code s3.bucket-name}: the bucket (required).</li>
 *     <li>{@code s3.prefix}: a folder in the bucket for the topics, for example {@code rawdata/} (default none), at most
 *     {@link AvroConfiguration#MAX_PREFIX_BYTES} bytes.</li>
 *     <li>{@code s3.region}: the bucket's region (default: {@code aws.region}, {@code AWS_REGION}, the profile's
 *     region, the EC2 instance metadata).</li>
 *     <li>{@code s3.credentials}: {@code default} (default: the chain of the AWS SDKs without SSO: system properties,
 *     environment, web identity, the profile in {@code AWS_PROFILE}, container and instance credentials; see
 *     {@link S3Credentials}), {@code profile} (the profile in {@code s3.profile}), {@code static}
 *     ({@code s3.access-key-id} and {@code s3.secret-access-key}) or {@code anonymous}.</li>
 *     <li>{@code s3.endpoint}: another endpoint than AWS's, for an S3-compatible store or an emulator.</li>
 *     <li>{@code s3.path-style-access}: {@code true} for path-style requests (default: true for a bucket name with
 *     dots, which virtual-hosted HTTPS cannot serve, else false).</li>
 *     <li>{@code s3.sse}: server-side encryption to ask for, {@code AES256} or {@code aws:kms} (default: the
 *     bucket's default encryption), and {@code s3.sse-kms-key-id} for {@code aws:kms}.</li>
 *     <li>{@code s3.http.version}: {@code http-1-1} (default; all AWS S3 speaks, on the JDK's
 *     {@code HttpURLConnection}), {@code http-2} or {@code http-3} (the JDK's {@code HttpClient}, Java 26 and later
 *     for HTTP/3), and {@code s3.http.connections}: how many {@code HttpClient}s HTTP/2 and HTTP/3 use, each with a
 *     connection of its own (default 8 for HTTP/2, 1 for HTTP/3).</li>
 *     <li>{@code s3.listing.min-interval-seconds}: how often a waiting consumer looks for new messages, in seconds
 *     (default 1; 0 looks as often as a receive asks).</li>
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
    static final String HTTP_VERSION = "s3.http.version";
    static final String HTTP_CONNECTIONS = "s3.http.connections";
    static final String POLL_INTERVAL = "s3.listing.min-interval-seconds";

    private static final int MAX_CONNECTIONS = 64;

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
        String prefix = AvroConfiguration.prefix(configuration, PREFIX);
        long pollInterval = AvroConfiguration.pollIntervalMillis(configuration, POLL_INTERVAL, 1);
        AvroUploadWindow window = AvroUploadWindow.of(configuration);
        S3Client s3 = client(configuration, AwsEnvironment.system(), null);
        return new AvroRawdataClient(new S3AvroStore(s3, prefix), window, limits, pollInterval);
    }

    /**
     * The bucket's client, as the configuration sets it up: the transport, the region, the credentials, the endpoint,
     * the encryption and the retry budget. The provider and the transport benchmark build it here, so the benchmark
     * measures what the provider runs.
     *
     * @param configuration the provider's configuration
     * @param environment   where the AWS settings outside the configuration come from
     * @param ssl           the TLS context, or null for the JVM's default
     * @return the client
     * @throws IllegalArgumentException if a value is wrong
     * @throws RawdataException         if no region is found
     */
    static S3Client client(Map<String, String> configuration, AwsEnvironment environment, SSLContext ssl) {
        String bucket = AvroConfiguration.required(configuration, BUCKET);
        boolean pathStyle = pathStyle(configuration, bucket);
        String encryption = encryption(configuration);
        String kmsKeyId = AvroConfiguration.optional(configuration, SSE_KMS_KEY_ID, null);
        if (kmsKeyId != null && !"aws:kms".equals(encryption)) {
            throw new IllegalArgumentException("Configuration '" + SSE_KMS_KEY_ID + "' needs '" + SSE + "' aws:kms");
        }
        String kind = AvroConfiguration.optional(configuration, CREDENTIALS, "default");
        S3Credentials.checkKind(kind); // before the region, whose lookup may ask the instance metadata
        URI endpoint = endpoint(configuration);
        long retryMillis = TimeUnit.SECONDS.toMillis(AvroConfiguration.retryMaxSeconds(configuration));
        S3Http.Version version = S3Http.Version.of(HTTP_VERSION, AvroConfiguration.optional(configuration, HTTP_VERSION,
                S3Http.Version.HTTP_1_1.value()));
        int connections = connections(configuration, version);

        S3Http credentialsHttp = S3Http.urlConnection(null); // the credential endpoints: STS, the container's, IMDS
        S3Http http = null;
        S3Credentials credentials = null;
        try {
            S3Credentials.Sources sources = new S3Credentials.Sources(environment, "us-east-1", credentialsHttp, Clock.systemUTC());
            String region = region(configuration, environment, sources);
            credentials = closing(S3Credentials.of(kind, key -> AvroConfiguration.optional(configuration, key, null),
                    environment, region, credentialsHttp, Clock.systemUTC()), credentialsHttp);
            http = S3Http.of(version, connections, ssl, HTTP_VERSION);
            S3Client.Bucket located = new S3Client.Bucket(endpoint != null ? endpoint : S3Endpoints.regional(region),
                    pathStyle, bucket, region, encryption, kmsKeyId);
            return new S3Client(http, located, credentials, retryMillis, TimeUnit.MILLISECONDS::sleep, Clock.systemUTC());
        } catch (RuntimeException e) {
            if (http != null) {
                http.close();
            }
            if (credentials != null) {
                credentials.close();
            } else {
                credentialsHttp.close();
            }
            throw e;
        }
    }

    private static String region(Map<String, String> configuration, AwsEnvironment environment,
                                 S3Credentials.Sources sources) {
        try {
            return S3Endpoints.region(AvroConfiguration.optional(configuration, REGION, null), environment, sources);
        } catch (IOException e) {
            throw new RawdataException("Starting the s3 client failed (set '" + REGION + "'): " + e.getMessage(), e);
        }
    }

    /**
     * Credentials that close the transport of their endpoints with them.
     */
    private static S3Credentials closing(S3Credentials credentials, S3Http http) {
        return new S3Credentials() {
            @Override
            Optional<S3Signer.Credentials> get() throws IOException {
                return credentials.get();
            }

            @Override
            void expire(S3Signer.Credentials refused) {
                credentials.expire(refused);
            }

            @Override
            public void close() {
                try {
                    credentials.close();
                } finally {
                    http.close();
                }
            }

            @Override
            public String toString() {
                return credentials.toString();
            }
        };
    }

    private static int connections(Map<String, String> configuration, S3Http.Version version) {
        String value = AvroConfiguration.optional(configuration, HTTP_CONNECTIONS, null);
        if (value == null) {
            return version == S3Http.Version.HTTP_2 ? 8 : 1;
        }
        int connections;
        try {
            connections = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Configuration '" + HTTP_CONNECTIONS + "' must be a number: " + value, e);
        }
        if (connections < 1 || connections > MAX_CONNECTIONS) {
            throw new IllegalArgumentException("Configuration '" + HTTP_CONNECTIONS + "' must be 1 to " + MAX_CONNECTIONS
                    + ": " + value);
        }
        if (version == S3Http.Version.HTTP_1_1 && connections != 1) {
            throw new IllegalArgumentException("Configuration '" + HTTP_CONNECTIONS + "' is for http-2 and http-3;"
                    + " http-1-1 opens a connection per concurrent request");
        }
        return connections;
    }

    private static URI endpoint(Map<String, String> configuration) {
        String value = AvroConfiguration.optional(configuration, ENDPOINT, null);
        if (value == null) {
            return null;
        }
        try {
            URI uri = new URI(value);
            if (uri.getScheme() == null || uri.getHost() == null) {
                throw new URISyntaxException(value, "needs a scheme and a host, such as https://s3.example.com");
            }
            if (!uri.getScheme().equals("https") && !uri.getScheme().equals("http")) {
                throw new URISyntaxException(value, "must be http or https");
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

    private static String encryption(Map<String, String> configuration) {
        String value = AvroConfiguration.optional(configuration, SSE, null);
        if (value == null || value.equals("AES256") || value.equals("aws:kms")) {
            return value;
        }
        throw new IllegalArgumentException("Configuration '" + SSE + "' must be AES256 or aws:kms: " + value);
    }
}

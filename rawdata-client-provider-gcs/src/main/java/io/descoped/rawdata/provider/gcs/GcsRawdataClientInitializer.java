package io.descoped.rawdata.provider.gcs;

import io.descoped.rawdata.api.RawdataClient;
import io.descoped.rawdata.api.RawdataException;
import io.descoped.rawdata.api.RawdataClientInitializer;
import io.descoped.rawdata.api.spi.RawdataLimits;
import io.descoped.rawdata.provider.avro.AvroConfiguration;
import io.descoped.rawdata.provider.avro.AvroRawdataClient;
import io.descoped.rawdata.provider.avro.AvroUploadWindow;
import io.descoped.service.provider.api.ProviderName;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * The {@code gcs} provider: topics as Avro files in a Google Cloud Storage bucket, through the GCS JSON API on the
 * JDK's HTTP client.
 * <p>
 * Configuration:
 * <ul>
 *     <li>{@code gcs.bucket-name}: the bucket (required).</li>
 *     <li>{@code gcs.prefix}: a folder in the bucket for the topics, for example {@code rawdata/} (default none), at most
 *     {@link AvroConfiguration#MAX_PREFIX_BYTES} bytes.</li>
 *     <li>{@code gcs.credential-provider}, as in 2.x: {@code service-account} (default: a key file,
 *     {@code gcs.service-account.key-file}), {@code compute-engine} (the metadata server of a Google Cloud runtime:
 *     GCE, GKE, Cloud Run), {@code application-default} (Application Default Credentials: the key file in
 *     {@code GOOGLE_APPLICATION_CREDENTIALS}, gcloud's application default credentials, or the metadata server) or
 *     {@code none} (for an emulator). Read as dynamic-configuration reads enums: case-insensitive, {@code -} as
 *     {@code _}.</li>
 *     <li>{@code gcs.endpoint}: another endpoint than Google's, for example an emulator's
 *     {@code http://localhost:4443}.</li>
 *     <li>{@code gcs.listing.min-interval-seconds}: how often a waiting consumer looks for new messages, in seconds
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
@ProviderName("gcs")
public final class GcsRawdataClientInitializer implements RawdataClientInitializer {

    static final String BUCKET = "gcs.bucket-name";
    static final String PREFIX = "gcs.prefix";
    static final String CREDENTIALS = "gcs.credential-provider";
    static final String KEY_FILE = "gcs.service-account.key-file";
    static final String ENDPOINT = "gcs.endpoint";
    static final String POLL_INTERVAL = "gcs.listing.min-interval-seconds";
    static final String HTTP_VERSION = "gcs.http.version";
    static final String HTTP_CONNECTIONS = "gcs.http.connections";

    /**
     * The HTTP version by default: HTTP/1.1, whose connection pool gives each concurrent upload a connection of its
     * own. Measured against GCS (design review gcs-3): one HTTP/2 connection carried half of HTTP/1.1's upload
     * throughput at 16 concurrent uploads.
     */
    static final GcsHttp.Version DEFAULT_HTTP_VERSION = GcsHttp.Version.HTTP_1_1;

    /**
     * The connections of HTTP/2 by default, which the JDK's client keeps one of per host and client. Measured, 8
     * connections carried about three quarters of HTTP/1.1's upload throughput, 1 connection less than half. HTTP/3
     * needs one: its streams do not hold each other up, and 4 connections were no faster than 1.
     */
    static final int DEFAULT_HTTP2_CONNECTIONS = 8;

    /**
     * The most HTTP clients of one gcs client, a fixed ceiling: each holds its own connections and selector thread.
     */
    static final int MAX_HTTP_CONNECTIONS = 64;

    /**
     * The values of {@code gcs.credential-provider}.
     */
    enum CredentialProvider {
        SERVICE_ACCOUNT, COMPUTE_ENGINE, APPLICATION_DEFAULT, NONE
    }

    /**
     * Creates the initializer; called by the service loader.
     */
    public GcsRawdataClientInitializer() {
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
        String endpoint = AvroConfiguration.optional(configuration, ENDPOINT, GcsClient.DEFAULT_ENDPOINT);
        CredentialProvider kind = AvroConfiguration.enumValue(configuration, CREDENTIALS, CredentialProvider.class,
                CredentialProvider.SERVICE_ACCOUNT);
        if (endpoint.regionMatches(true, 0, "http://", 0, 7) && kind != CredentialProvider.NONE) {
            // a bearer token would go in clear text; an emulator on http takes none
            throw new IllegalArgumentException("Configuration '" + ENDPOINT + "' is plain http (" + endpoint
                    + "): it would carry an access token in clear text; use https, or '" + CREDENTIALS + "' none for an emulator");
        }
        GcsHttp http = http(configuration);
        long retryMillis = TimeUnit.SECONDS.toMillis(AvroConfiguration.retryMaxSeconds(configuration));
        GcsClient client = new GcsClient(http, endpoint, loadCredentials(configuration, http.first()), retryMillis);
        return new AvroRawdataClient(new GcsAvroStore(client, bucket, prefix), window, limits, pollInterval);
    }

    /**
     * The HTTP clients of {@code gcs.http.version} and {@code gcs.http.connections}.
     */
    static GcsHttp http(Map<String, String> configuration) {
        GcsHttp.Version version = AvroConfiguration.enumValue(configuration, HTTP_VERSION, GcsHttp.Version.class,
                DEFAULT_HTTP_VERSION);
        HttpClient.Version jdk = version.jdk(HTTP_VERSION);
        long connections = AvroConfiguration.positive(configuration, HTTP_CONNECTIONS,
                version == GcsHttp.Version.HTTP_2 ? DEFAULT_HTTP2_CONNECTIONS : 1);
        if (connections > MAX_HTTP_CONNECTIONS) {
            throw new IllegalArgumentException("Configuration '" + HTTP_CONNECTIONS + "' is at most "
                    + MAX_HTTP_CONNECTIONS + ": " + connections);
        }
        return GcsHttp.of(jdk, (int) connections, GcsClient.CONNECT_TIMEOUT);
    }

    static GcsCredentials loadCredentials(Map<String, String> configuration, HttpClient http) {
        CredentialProvider kind = AvroConfiguration.enumValue(configuration, CREDENTIALS, CredentialProvider.class,
                CredentialProvider.SERVICE_ACCOUNT);
        try {
            return switch (kind) {
                case SERVICE_ACCOUNT -> GcsCredentials.fromFile(Path.of(AvroConfiguration.required(configuration, KEY_FILE)), http);
                case COMPUTE_ENGINE -> GcsCredentials.computeEngine(System.getenv(), http);
                case APPLICATION_DEFAULT -> GcsCredentials.applicationDefault(System.getenv(), Path.of(System.getProperty("user.home")), http);
                case NONE -> GcsCredentials.NONE;
            };
        } catch (IOException e) {
            throw new RawdataException("Cannot load the " + kind.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-')
                    + " credentials (" + CREDENTIALS + "): " + e.getMessage(), e);
        }
    }
}

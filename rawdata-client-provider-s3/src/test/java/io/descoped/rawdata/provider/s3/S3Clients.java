package io.descoped.rawdata.provider.s3;

import io.descoped.rawdata.provider.s3.test.S3Mock;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.HashMap;
import java.util.Map;

/**
 * S3 clients built the way the provider builds its own ({@link S3RawdataClientInitializer#clientBuilder}), on
 * {@link S3Http}, for the store under test. The fixtures in {@link S3Mock} keep their own client, apart from it.
 */
final class S3Clients {

    /** The largest upload these clients are timed for. */
    static final long LARGEST_UPLOAD = 64L * 1024 * 1024;

    private S3Clients() {
    }

    /**
     * A client of S3Mock, as the provider makes it.
     *
     * @return a new client; the caller closes it
     */
    static S3Client mock() {
        return client(S3Mock.endpoint(), Map.of(),
                StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")));
    }

    /**
     * A client of an endpoint, as the provider makes it, with the given extra configuration.
     *
     * @param endpoint      the endpoint
     * @param configuration more configuration, such as {@code s3.http.version}
     * @param credentials   the credentials
     * @return a new client; the caller closes it
     */
    static S3Client client(String endpoint, Map<String, String> configuration, AwsCredentialsProvider credentials) {
        return S3RawdataClientInitializer.clientBuilder(configuration(endpoint, configuration), LARGEST_UPLOAD,
                credentials, new S3Throttling()).build();
    }

    /**
     * A client of an endpoint on the given HTTP client, as the provider makes it otherwise.
     *
     * @param endpoint the endpoint
     * @param http     the HTTP client, which the S3 client owns
     * @return a new client; the caller closes it
     */
    static S3Client client(String endpoint, SdkHttpClient.Builder<?> http) {
        return S3RawdataClientInitializer.clientBuilder(configuration(endpoint, Map.of()), http,
                AnonymousCredentialsProvider.create(), new S3Throttling()).build();
    }

    private static Map<String, String> configuration(String endpoint, Map<String, String> more) {
        Map<String, String> configuration = new HashMap<>(more);
        configuration.put(S3RawdataClientInitializer.BUCKET, S3Mock.BUCKET);
        configuration.put(S3RawdataClientInitializer.ENDPOINT, endpoint);
        configuration.put(S3RawdataClientInitializer.REGION, "us-east-1");
        configuration.put(S3RawdataClientInitializer.PATH_STYLE, "true");
        return configuration;
    }
}

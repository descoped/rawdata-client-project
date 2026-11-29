package io.descoped.rawdata.provider.s3;

import io.descoped.rawdata.api.RawdataException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The client the configuration sets up, without a store behind it.
 */
class S3RawdataClientInitializerTest {

    @TempDir
    Path home;

    /** An environment with nothing set, no shared files and no instance metadata. */
    private AwsEnvironment empty() {
        Map<String, String> variables = Map.of("AWS_EC2_METADATA_DISABLED", "true");
        return new AwsEnvironment(variables::get, name -> null, home);
    }

    private static Map<String, String> configuration() {
        Map<String, String> configuration = new HashMap<>();
        configuration.put(S3RawdataClientInitializer.BUCKET, "b");
        configuration.put(S3RawdataClientInitializer.CREDENTIALS, "anonymous");
        return configuration;
    }

    /**
     * Without a region anywhere, starting fails and names the key to set.
     */
    @Test
    void noRegionFailsTheStart() {
        Map<String, String> configuration = configuration();
        AwsEnvironment environment = empty();
        RawdataException failed = assertThrows(RawdataException.class,
                () -> S3RawdataClientInitializer.client(configuration, environment, null));
        assertTrue(failed.getMessage().contains("s3.region"), failed.getMessage());
    }

    /**
     * A region from the configuration starts a client, which closes its transports and credentials.
     */
    @Test
    void aConfiguredRegionStartsAClient() {
        Map<String, String> configuration = configuration();
        configuration.put(S3RawdataClientInitializer.REGION, "eu-north-1");
        S3Client s3 = S3RawdataClientInitializer.client(configuration, empty(), null);
        assertDoesNotThrow(s3::close);
    }

    /**
     * A wrong endpoint, credentials kind or value is refused before anything is opened.
     */
    @Test
    void wrongValuesAreRefused() {
        for (Map.Entry<String, String> wrong : Map.of(
                S3RawdataClientInitializer.ENDPOINT, "ftp://s3.example.com",
                S3RawdataClientInitializer.CREDENTIALS, "sso",
                S3RawdataClientInitializer.SSE_KMS_KEY_ID, "k").entrySet()) {
            Map<String, String> configuration = configuration();
            configuration.put(S3RawdataClientInitializer.REGION, "eu-north-1");
            configuration.put(wrong.getKey(), wrong.getValue());
            AwsEnvironment environment = empty();
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                    () -> S3RawdataClientInitializer.client(configuration, environment, null));
            assertTrue(refused.getMessage().contains(wrong.getKey()), refused.getMessage());
        }
    }

    /**
     * A wrong credentials kind is named, also when no region is found, since it is checked first.
     */
    @Test
    void aWrongCredentialsKindIsNamedBeforeTheRegionIsLookedUp() {
        Map<String, String> configuration = configuration();
        configuration.put(S3RawdataClientInitializer.CREDENTIALS, "sso");
        AwsEnvironment environment = empty();
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> S3RawdataClientInitializer.client(configuration, environment, null));
        assertTrue(refused.getMessage().contains(S3RawdataClientInitializer.CREDENTIALS), refused.getMessage());
    }

    /**
     * HTTP/3 before Java 26 is refused once the credentials are made, and they are closed again.
     */
    @Test
    void http3IsRefusedBeforeJava26() {
        org.junit.jupiter.api.Assumptions.assumeTrue(Runtime.version().feature() < 26);
        Map<String, String> configuration = configuration();
        configuration.put(S3RawdataClientInitializer.REGION, "eu-north-1");
        configuration.put(S3RawdataClientInitializer.HTTP_VERSION, "http-3");
        AwsEnvironment environment = empty();
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> S3RawdataClientInitializer.client(configuration, environment, null));
        assertTrue(refused.getMessage().contains(S3RawdataClientInitializer.HTTP_VERSION), refused.getMessage());
    }
}

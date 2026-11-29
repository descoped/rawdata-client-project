package io.descoped.rawdata.provider.s3;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/**
 * SeaweedFS's S3 API in Docker, over TLS, where it speaks HTTP/2: an S3-compatible store for the HTTP/2 path, which
 * AWS S3 (HTTP/1.1 only) and S3Mock cannot test. Its certificate is made for the run with the JDK's {@code keytool}
 * and trusted only by the clients made here.
 */
final class SeaweedFs {

    /** The bucket the tests use. */
    static final String BUCKET = "rawdata";

    private static final int PORT = 8333;
    private static final String PASSWORD = "changeit"; // NOSONAR: a throwaway key store of a test's own certificate
    private static final SSLContext TRUST;
    private static final TrustManager[] TRUST_MANAGERS;

    @SuppressWarnings("resource") // stopped by Testcontainers when the JVM exits
    private static final GenericContainer<?> SERVER;

    static {
        try {
            Path folder = Files.createTempDirectory("seaweedfs-tls");
            KeyStore keys = keyStore(folder.resolve("tls.p12"));
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(keys);
            TRUST = SSLContext.getInstance("TLS");
            TRUST_MANAGERS = trust.getTrustManagers();
            TRUST.init(null, TRUST_MANAGERS, null);
            Certificate certificate = keys.getCertificate("s3");
            Key key = keys.getKey("s3", PASSWORD.toCharArray());
            SERVER = new GenericContainer<>("chrislusf/seaweedfs:4.55")
                    .withCopyToContainer(Transferable.of(pem("CERTIFICATE", certificate.getEncoded())), "/tls/cert.pem")
                    .withCopyToContainer(Transferable.of(pem("PRIVATE KEY", key.getEncoded())), "/tls/key.pem")
                    .withCommand("server", "-s3", "-s3.port=" + PORT, "-s3.cert.file=/tls/cert.pem",
                            "-s3.key.file=/tls/key.pem")
                    .withExposedPorts(PORT)
                    // the S3 API answers once its filer has joined, a moment after it starts
                    .waitingFor(Wait.forLogMessage(".*noticed .filer.*", 1)
                            .withStartupTimeout(Duration.ofMinutes(2)));
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException("Making the test certificate failed", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while making the test certificate", e);
        }
        SERVER.start();
        createBucket();
    }

    private SeaweedFs() {
    }

    /**
     * The store's endpoint.
     *
     * @return {@code https://localhost:port}
     */
    static String endpoint() {
        return "https://localhost:" + SERVER.getMappedPort(PORT);
    }

    /**
     * The TLS context that trusts the store's certificate.
     *
     * @return the context
     */
    static SSLContext trust() {
        return TRUST;
    }

    /**
     * A builder of JDK HTTP clients of the given version that trust the store's certificate.
     *
     * @param version the version to ask for
     * @return the builder
     */
    static HttpClient.Builder http(HttpClient.Version version) {
        return HttpClient.newBuilder().version(version).sslContext(TRUST).connectTimeout(S3Http.CONNECT_TIMEOUT);
    }

    /**
     * A client of a bucket of the store as the provider makes it, over the given HTTP version.
     *
     * @param bucket  the bucket
     * @param version {@code http-1-1} or {@code http-2}
     * @return a new client; the caller closes it
     */
    static S3Client client(String bucket, String version) {
        Map<String, String> configuration = new HashMap<>();
        configuration.put(S3RawdataClientInitializer.BUCKET, bucket);
        configuration.put(S3RawdataClientInitializer.REGION, "us-east-1");
        configuration.put(S3RawdataClientInitializer.ENDPOINT, endpoint());
        configuration.put(S3RawdataClientInitializer.PATH_STYLE, "true");
        configuration.put(S3RawdataClientInitializer.CREDENTIALS, "static");
        configuration.put(S3RawdataClientInitializer.ACCESS_KEY_ID, "test");
        configuration.put(S3RawdataClientInitializer.SECRET_ACCESS_KEY, "test");
        configuration.put(S3RawdataClientInitializer.HTTP_VERSION, version);
        if (version.equals("http-2")) {
            configuration.put(S3RawdataClientInitializer.HTTP_CONNECTIONS, "2");
        }
        configuration.put("retry.max-seconds", "1");
        return S3RawdataClientInitializer.client(configuration, AwsEnvironment.system(), TRUST);
    }

    /**
     * Creates the bucket with the SDK, which the tests keep for such chores; the container is ready once the filer
     * behind the S3 API has joined it.
     */
    private static void createBucket() {
        try (software.amazon.awssdk.services.s3.S3Client s3 = software.amazon.awssdk.services.s3.S3Client.builder()
                .httpClientBuilder(UrlConnectionHttpClient.builder().tlsTrustManagersProvider(() -> TRUST_MANAGERS))
                .endpointOverride(URI.create(endpoint()))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .forcePathStyle(true)
                .build()) {
            s3.createBucket(create -> create.bucket(BUCKET));
        }
    }

    private static KeyStore keyStore(Path file) throws IOException, GeneralSecurityException, InterruptedException {
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        Process process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "s3", "-keyalg", "EC",
                "-groupname", "secp256r1", "-validity", "2", "-dname", "CN=localhost",
                "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-keystore", file.toString(), "-storetype", "PKCS12",
                "-storepass", PASSWORD, "-keypass", PASSWORD)
                .redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0) {
            throw new IOException("keytool failed: " + output);
        }
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(file)) {
            keys.load(in, PASSWORD.toCharArray());
        }
        return keys;
    }

    private static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(der)
                + "\n-----END " + type + "-----\n";
    }
}

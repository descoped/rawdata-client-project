package io.descoped.rawdata.provider.s3;

import io.descoped.rawdata.provider.avro.AvroSingleFetch;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every credential source, the default chain's order and the refresh of temporary credentials, against the JDK's HTTP
 * server playing STS, the instance metadata and a container's endpoint, with an environment of the test's own.
 */
class S3CredentialsTest {

    private static final Instant NOW = Instant.parse("2026-11-29T12:00:00Z");

    @TempDir
    Path home;

    private final Map<String, String> variables = new HashMap<>();
    private final Map<String, String> properties = new HashMap<>();
    private final MutableClock clock = new MutableClock(NOW);
    private final S3Http http = S3Http.urlConnection(null);
    private FakeServer server;

    @AfterEach
    void close() {
        http.close();
        if (server != null) {
            server.close();
        }
    }

    private AwsEnvironment environment() {
        return new AwsEnvironment(variables::get, properties::get, home);
    }

    /**
     * The instance metadata's answers: a session token, the role in the folder listing, and the role's credentials.
     */
    private static FakeServer.Answer metadata(String path, String role, FakeServer.Answer credentials) {
        if (path.equals("/latest/api/token")) {
            return FakeServer.Answer.of(200, "t");
        }
        return path.endsWith("/") ? FakeServer.Answer.of(200, role) : credentials;
    }

    private S3Credentials credentials(String kind, Map<String, String> settings) {
        return S3Credentials.of(kind, settings::get, environment(), "eu-north-1", http, clock);
    }

    private S3Credentials chain() {
        return credentials("default", Map.of());
    }

    private void file(String relative, String content) throws IOException {
        Path file = home.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private static String stsAnswer(String id, Instant expiration) {
        return "<AssumeRoleResponse><AssumeRoleResult><Credentials><AccessKeyId>" + id + "</AccessKeyId>"
                + "<SecretAccessKey>sts-secret</SecretAccessKey><SessionToken>sts-token</SessionToken><Expiration>"
                + expiration + "</Expiration></Credentials></AssumeRoleResult></AssumeRoleResponse>";
    }

    private static String json(String id, String tokenField, Instant expiration) {
        return "{\"AccessKeyId\":\"" + id + "\",\"SecretAccessKey\":\"s\",\"" + tokenField + "\":\"t\",\"Expiration\":\""
                + expiration + "\"}";
    }

    @Test
    void staticAndAnonymous() throws IOException {
        S3Signer.Credentials keys = credentials("static", Map.of("s3.access-key-id", "A", "s3.secret-access-key", "S")).get().orElseThrow();
        assertEquals(new S3Signer.Credentials("A", "S", null), keys);
        assertTrue(credentials("anonymous", Map.of()).get().isEmpty());
        assertEquals("anonymous", S3Credentials.ANONYMOUS.toString());
        Map<String, String> noSecret = Map.of("s3.access-key-id", "A");
        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class, () -> credentials("static", noSecret));
        assertTrue(missing.getMessage().contains("s3.secret-access-key"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> credentials("profile", Map.of())).getMessage().contains("s3.profile"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> credentials("magic", Map.of())).getMessage().contains("s3.credentials"));
    }

    @Test
    void theChainTakesSystemPropertiesThenTheEnvironment() throws IOException {
        variables.put("AWS_ACCESS_KEY_ID", "ENV");
        variables.put("AWS_SECRET_ACCESS_KEY", "env-secret");
        variables.put("AWS_SESSION_TOKEN", "env-token");
        assertEquals(new S3Signer.Credentials("ENV", "env-secret", "env-token"), chain().get().orElseThrow());
        properties.put("aws.accessKeyId", "PROP");
        properties.put("aws.secretKey", "prop-secret");
        assertEquals(new S3Signer.Credentials("PROP", "prop-secret", null), chain().get().orElseThrow());
    }

    @Test
    void theChainKeepsTheSourceItFoundFirst() throws IOException {
        variables.put("AWS_ACCESS_KEY_ID", "ENV");
        variables.put("AWS_SECRET_ACCESS_KEY", "s");
        S3Credentials chain = chain();
        chain.get();
        variables.put("AWS_ACCESS_KEY_ID", "OTHER");
        assertEquals("ENV", chain.get().orElseThrow().accessKeyId());
        assertTrue(chain.toString().contains("default chain"));
    }

    @Test
    void aProfileWithKeysFromEitherFile() throws IOException {
        file(".aws/credentials", """
                [default]
                aws_access_key_id = DEF
                aws_secret_access_key = d # a comment
                [work]
                aws_access_key_id=WORK
                aws_secret_access_key=w
                aws_session_token=wt
                """);
        file(".aws/config", """
                [profile cfg]
                aws_access_key_id = CFG
                aws_secret_access_key = c
                s3 =
                  max_concurrent_requests = 9
                [sso-session x]
                sso_region = eu-north-1
                """);
        assertEquals(new S3Signer.Credentials("DEF", "d", null), chain().get().orElseThrow());
        variables.put("AWS_PROFILE", "work");
        assertEquals(new S3Signer.Credentials("WORK", "w", "wt"), chain().get().orElseThrow());
        assertEquals("CFG", credentials("profile", Map.of("s3.profile", "cfg")).get().orElseThrow().accessKeyId());
        S3Credentials missing = credentials("profile", Map.of("s3.profile", "nope"));
        assertTrue(assertThrows(S3Credentials.RefusedException.class, missing::get).getMessage().contains("No profile 'nope'"));
    }

    @Test
    void theSharedFilesCanBeElsewhere() throws IOException {
        file("elsewhere/creds", "[default]\naws_access_key_id = MOVED\naws_secret_access_key = m\n");
        variables.put("AWS_SHARED_CREDENTIALS_FILE", "~/elsewhere/creds");
        assertEquals("MOVED", chain().get().orElseThrow().accessKeyId());
    }

    @Test
    void anSsoProfileWithoutItsSessionIsRefusedByName() throws IOException {
        file(".aws/config", "[profile dev]\nsso_session = my\nsso_account_id = 1\n");
        S3Credentials sso = credentials("profile", Map.of("s3.profile", "dev"));
        String message = assertThrows(S3Credentials.RefusedException.class, sso::get).getMessage();
        assertTrue(message.contains("[sso-session my]"), message);
    }

    @Test
    void aProfileWithoutCredentialsOrWithACycleIsRefused() throws IOException {
        file(".aws/config", """
                [profile empty]
                region = eu-north-1
                [profile a]
                role_arn = arn:r
                source_profile = b
                [profile b]
                role_arn = arn:r
                source_profile = a
                [profile lonely]
                role_arn = arn:r
                [profile odd]
                role_arn = arn:r
                credential_source = Moon
                """);
        assertThrows(S3Credentials.RefusedException.class, () -> credentials("profile", Map.of("s3.profile", "empty")).get());
        assertTrue(assertThrows(S3Credentials.RefusedException.class, () -> credentials("profile", Map.of("s3.profile", "a")).get())
                .getMessage().contains("its own source_profile"));
        assertThrows(S3Credentials.RefusedException.class, () -> credentials("profile", Map.of("s3.profile", "lonely")).get());
        assertTrue(assertThrows(S3Credentials.RefusedException.class, () -> credentials("profile", Map.of("s3.profile", "odd")).get())
                .getMessage().contains("Moon"));
    }

    @Test
    void aRoleIsAssumedWithItsSourceProfilesKeysThroughSts() throws IOException {
        server = new FakeServer(r -> FakeServer.Answer.of(200, stsAnswer("ROLE1", NOW.plus(Duration.ofHours(1)))));
        variables.put("AWS_ENDPOINT_URL_STS", server.uri().toString());
        file(".aws/config", """
                [profile deploy]
                role_arn = arn:aws:iam::1:role/x
                source_profile = base
                external_id = ext
                role_session_name = me
                duration_seconds = 900
                """);
        file(".aws/credentials", "[base]\naws_access_key_id = BASE\naws_secret_access_key = b\n");
        S3Credentials role = credentials("profile", Map.of("s3.profile", "deploy"));
        assertEquals(new S3Signer.Credentials("ROLE1", "sts-secret", "sts-token"), role.get().orElseThrow());
        FakeServer.Received call = server.last();
        assertEquals("POST", call.method());
        assertTrue(call.header("authorization").startsWith("AWS4-HMAC-SHA256 Credential=BASE/20261129/eu-north-1/sts/aws4_request"));
        String form = call.text();
        assertTrue(form.contains("Action=AssumeRole&") && form.contains("RoleArn=arn%3Aaws%3Aiam%3A%3A1%3Arole%2Fx")
                && form.contains("RoleSessionName=me") && form.contains("ExternalId=ext") && form.contains("DurationSeconds=900"), form);
        assertTrue(role.toString().contains("role arn:aws:iam::1:role/x"));
        assertFalse(role.toString().contains("sts-secret"));
    }

    @Test
    void aRoleTakesItsSourceFromTheEnvironment() throws IOException {
        server = new FakeServer(r -> FakeServer.Answer.of(200, stsAnswer("ROLE2", NOW.plus(Duration.ofHours(1)))));
        variables.put("AWS_ENDPOINT_URL_STS", server.uri() + "/");
        file(".aws/config", "[default]\nrole_arn = arn:r\ncredential_source = Environment\n");
        S3Credentials noSource = chain();
        assertTrue(assertThrows(S3Credentials.RefusedException.class, noSource::get).getMessage().contains("environment"));
        variables.put("AWS_ACCESS_KEY_ID", "SRC");
        variables.put("AWS_SECRET_ACCESS_KEY", "s");
        // with keys in the environment the chain takes them before the profile; the profile itself assumes the role
        assertEquals("ROLE2", credentials("profile", Map.of("s3.profile", "default")).get().orElseThrow().accessKeyId());
        assertTrue(server.last().header("authorization").contains("Credential=SRC/"));
    }

    @Test
    void webIdentityFromTheEnvironmentOrAProfileIsExchangedUnsigned() throws IOException {
        server = new FakeServer(r -> FakeServer.Answer.of(200, stsAnswer("WEB", NOW.plus(Duration.ofHours(1)))
                .replace("AssumeRole", "AssumeRoleWithWebIdentity")));
        variables.put("AWS_ENDPOINT_URL_STS", server.uri().toString());
        file("token", "the.jwt.token\n");
        variables.put("AWS_WEB_IDENTITY_TOKEN_FILE", home.resolve("token").toString());
        variables.put("AWS_ROLE_ARN", "arn:web");
        variables.put("AWS_ROLE_SESSION_NAME", "pod");
        assertEquals("WEB", chain().get().orElseThrow().accessKeyId());
        FakeServer.Received call = server.last();
        assertNull(call.header("authorization"));
        assertTrue(call.text().contains("Action=AssumeRoleWithWebIdentity") && call.text().contains("WebIdentityToken=the.jwt.token")
                && call.text().contains("RoleSessionName=pod"), call.text());

        variables.clear();
        file(".aws/config", "[profile irsa]\nrole_arn = arn:web2\nweb_identity_token_file = ~/token\n");
        variables.put("AWS_ENDPOINT_URL_STS", server.uri().toString());
        assertEquals("WEB", credentials("profile", Map.of("s3.profile", "irsa")).get().orElseThrow().accessKeyId());
        assertTrue(server.last().text().contains("RoleSessionName=rawdata-client-"), "a session name of its own");

        variables.put("AWS_WEB_IDENTITY_TOKEN_FILE", home.resolve("no-such-token").toString());
        variables.put("AWS_ROLE_ARN", "arn:web");
        assertThrows(S3Credentials.RefusedException.class, () -> chain().get());
    }

    @Test
    void anStsRefusalIsRefusedAndAnOutageIsNot() throws IOException {
        server = new FakeServer(r -> FakeServer.Answer.of(403, "<ErrorResponse><Error><Code>AccessDenied</Code><Message>no</Message>"
                + "</Error></ErrorResponse>"));
        variables.put("AWS_ENDPOINT_URL_STS", server.uri().toString());
        file("token", "jwt");
        variables.put("AWS_WEB_IDENTITY_TOKEN_FILE", home.resolve("token").toString());
        variables.put("AWS_ROLE_ARN", "arn:web");
        String message = assertThrows(S3Credentials.RefusedException.class, () -> chain().get()).getMessage();
        assertTrue(message.contains("403 AccessDenied: no"), message);
        server.handler(r -> FakeServer.Answer.of(400, "<ErrorResponse><Error><Code>Throttling</Code></Error></ErrorResponse>"));
        IOException throttled = assertThrows(IOException.class, () -> chain().get());
        assertFalse(throttled instanceof S3Credentials.RefusedException, "throttling may pass");
        server.handler(r -> FakeServer.Answer.of(503));
        assertFalse(assertThrows(IOException.class, () -> chain().get()) instanceof S3Credentials.RefusedException);
    }

    @Test
    void aContainersEndpointWithItsToken() throws IOException {
        server = new FakeServer(r -> FakeServer.Answer.of(200, json("CONT", "Token", NOW.plus(Duration.ofHours(6)))));
        variables.put("AWS_CONTAINER_CREDENTIALS_FULL_URI", server.uri() + "/creds");
        file("pod-token", "pod-identity-token\n");
        variables.put("AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE", home.resolve("pod-token").toString());
        assertEquals(new S3Signer.Credentials("CONT", "s", "t"), chain().get().orElseThrow());
        assertEquals("/creds", server.last().path());
        assertEquals("pod-identity-token", server.last().header("authorization"));
        variables.remove("AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE");
        variables.put("AWS_CONTAINER_AUTHORIZATION_TOKEN", "plain-token");
        chain().get();
        assertEquals("plain-token", server.last().header("authorization"));
        variables.put("AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE", home.resolve("no-such-token").toString());
        assertThrows(S3Credentials.RefusedException.class, () -> chain().get(), "an unreadable token file is refused, not retried");
    }

    @Test
    void aContainersFullUriMustBeSafe() throws IOException {
        assertEquals("https://example.com/x", S3Credentials.Sources.containerUri("https://example.com/x").toString());
        assertEquals("http://169.254.170.23/v1/credentials", S3Credentials.Sources.containerUri("http://169.254.170.23/v1/credentials").toString());
        assertEquals("http://127.0.0.1:1/x", S3Credentials.Sources.containerUri("http://127.0.0.1:1/x").toString());
        assertThrows(S3Credentials.RefusedException.class, () -> S3Credentials.Sources.containerUri("http://example.com/x"));
        assertThrows(S3Credentials.RefusedException.class, () -> S3Credentials.Sources.containerUri("ftp://127.0.0.1/x"));
        assertThrows(S3Credentials.RefusedException.class, () -> S3Credentials.Sources.containerUri("http://bad host/"));
        variables.put("AWS_CONTAINER_CREDENTIALS_FULL_URI", "http://example.com/creds");
        assertThrows(S3Credentials.RefusedException.class, () -> chain().get());
    }

    @Test
    void theInstanceMetadataWithASessionToken() throws IOException {
        server = new FakeServer(r -> switch (r.method() + " " + r.path()) {
            case "PUT /latest/api/token" -> FakeServer.Answer.of(200, "imds-token");
            case "GET /latest/meta-data/iam/security-credentials/" -> FakeServer.Answer.of(200, "my-role\n");
            case "GET /latest/meta-data/iam/security-credentials/my-role" ->
                    FakeServer.Answer.of(200, "{\"Code\":\"Success\"," + json("EC2", "Token", NOW.plus(Duration.ofHours(6))).substring(1));
            case "GET /latest/meta-data/placement/region" -> FakeServer.Answer.of(200, "eu-west-1");
            default -> FakeServer.Answer.of(404);
        });
        variables.put("AWS_EC2_METADATA_SERVICE_ENDPOINT", server.uri() + "/");
        assertEquals(new S3Signer.Credentials("EC2", "s", "t"), chain().get().orElseThrow());
        List<FakeServer.Received> calls = server.received();
        assertEquals("21600", calls.get(0).header("x-aws-ec2-metadata-token-ttl-seconds"));
        assertEquals("imds-token", calls.get(1).header("x-aws-ec2-metadata-token"));
        assertEquals("imds-token", calls.get(2).header("x-aws-ec2-metadata-token"));

        S3Credentials.Sources sources = new S3Credentials.Sources(environment(), "x", http, clock);
        assertEquals("eu-west-1", S3Endpoints.region(null, environment(), sources));

        server.handler(r -> metadata(r.path(), "", FakeServer.Answer.of(404)));
        assertTrue(assertThrows(S3Credentials.RefusedException.class, () -> chain().get()).getMessage().contains("no IAM role"));
        server.handler(r -> metadata(r.path(), "r", FakeServer.Answer.of(200, "{\"Code\":\"Failed\"}")));
        assertThrows(S3Credentials.RefusedException.class, () -> chain().get());
    }

    @Test
    void withNothingFoundAndTheMetadataDisabledTheChainNamesWhatItTried() {
        variables.put("AWS_EC2_METADATA_DISABLED", "true");
        String message = assertThrows(S3Credentials.RefusedException.class, () -> chain().get()).getMessage();
        assertTrue(message.contains("environment (AWS_ACCESS_KEY_ID)") && message.contains("profile 'default'")
                && message.contains("EC2 instance metadata (disabled)"), message);
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aCredentialProcessRunsInTheShellByItsAbsolutePath() {
        assertEquals(java.util.List.of("/bin/sh", "-c", "aws x"), S3Credentials.Sources.shell("aws x"));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aCredentialProcess() throws IOException {
        file(".aws/config", """
                [profile proc]
                credential_process = printf '%s' '{"Version":1,"AccessKeyId":"PROC",\
                "SecretAccessKey":"p","SessionToken":"pt","Expiration":"2026-11-29T13:00:00+00:00"}'
                [profile v2]
                credential_process = echo '{"Version":2}'
                [profile fails]
                credential_process = exit 3
                """);
        assertEquals(new S3Signer.Credentials("PROC", "p", "pt"), credentials("profile", Map.of("s3.profile", "proc")).get().orElseThrow());
        assertThrows(S3Credentials.RefusedException.class, () -> credentials("profile", Map.of("s3.profile", "v2")).get());
        assertTrue(assertThrows(S3Credentials.RefusedException.class, () -> credentials("profile", Map.of("s3.profile", "fails")).get())
                .getMessage().contains("status 3"));
    }

    @Test
    void temporaryCredentialsAreKeptUntilShortlyBeforeTheyExpire() throws IOException {
        AtomicReference<Integer> fetches = new AtomicReference<>(0);
        AtomicReference<IOException> failure = new AtomicReference<>();
        S3Credentials.Refreshing refreshing = new S3Credentials.Refreshing("test", () -> {
            if (failure.get() != null) {
                throw failure.get();
            }
            fetches.set(fetches.get() + 1);
            return new S3Credentials.Fetched(new S3Signer.Credentials("T" + fetches.get(), "s", "t"),
                    clock.instant().plus(Duration.ofHours(1)));
        }, clock);
        assertEquals("T1", refreshing.get().orElseThrow().accessKeyId());
        clock.add(Duration.ofMinutes(54));
        assertEquals("T1", refreshing.get().orElseThrow().accessKeyId(), "kept");
        clock.add(Duration.ofMinutes(1));
        assertEquals("T2", refreshing.get().orElseThrow().accessKeyId(), "within five minutes of expiring");

        clock.add(Duration.ofMinutes(56));
        failure.set(new IOException("down"));
        assertEquals("T2", refreshing.get().orElseThrow().accessKeyId(), "still valid, so used while the source is down");
        clock.add(Duration.ofMinutes(3).plusSeconds(30));
        assertThrows(IOException.class, refreshing::get, "not in their last minute, as the SDKs");

        assertThrows(IOException.class, refreshing::get, "the failure is kept for a moment, not fetched again");
        failure.set(null);
        clock.add(AvroSingleFetch.FAILURE_KEPT);
        S3Signer.Credentials current = refreshing.get().orElseThrow();
        refreshing.expire(new S3Signer.Credentials("OTHER", "s", "t"));
        assertEquals(current, refreshing.get().orElseThrow(), "other credentials' expiry changes nothing");
        refreshing.expire(current);
        assertEquals("T4", refreshing.get().orElseThrow().accessKeyId(), "fetched again once S3 said they expired");
    }

    /**
     * While the source is down, the kept credentials still valid, calls at the same instant fetch once, not once each:
     * the failure is kept for a moment, as gcs keeps a failed token fetch.
     */
    @Test
    void aFailedRefreshIsNotRepeatedByEveryCall() throws IOException {
        AtomicInteger attempts = new AtomicInteger();
        AtomicReference<Boolean> down = new AtomicReference<>(false);
        S3Credentials.Refreshing refreshing = new S3Credentials.Refreshing("test", () -> {
            attempts.incrementAndGet();
            if (down.get()) {
                throw new IOException("down");
            }
            return new S3Credentials.Fetched(new S3Signer.Credentials("T", "s", "t"), clock.instant().plus(Duration.ofHours(1)));
        }, clock);
        refreshing.get();
        clock.add(Duration.ofMinutes(56)); // within the refresh margin, before stale
        down.set(true);
        attempts.set(0);
        for (int call = 0; call < 3; call++) {
            assertEquals("T", refreshing.get().orElseThrow().accessKeyId(), "the kept ones, while still valid");
        }
        assertEquals(1, attempts.get(), "one fetch for three calls at the same instant");
    }

    /**
     * Two callers while the source hangs and then fails share one fetch: the second does not wait for the first and
     * then fetch again.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void callersDuringAFailingRefreshShareOneFetch() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        CountDownLatch inFetch = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Boolean> down = new AtomicReference<>(false);
        S3Credentials.Refreshing refreshing = new S3Credentials.Refreshing("test", () -> {
            if (down.get()) {
                attempts.incrementAndGet();
                inFetch.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new IOException("down");
            }
            return new S3Credentials.Fetched(new S3Signer.Credentials("T", "s", "t"), clock.instant().plus(Duration.ofHours(1)));
        }, clock);
        refreshing.get();
        clock.add(Duration.ofMinutes(56));
        down.set(true);
        CompletableFuture<Optional<S3Signer.Credentials>> first = caller(refreshing);
        assertTrue(inFetch.await(10, TimeUnit.SECONDS), "the first caller fetches");
        CompletableFuture<Optional<S3Signer.Credentials>> second = caller(refreshing);
        awaitWaiting(second);
        release.countDown();
        assertEquals("T", first.get(10, TimeUnit.SECONDS).orElseThrow().accessKeyId(), "the kept ones, still valid");
        assertEquals("T", second.get(10, TimeUnit.SECONDS).orElseThrow().accessKeyId(), "the fetch's outcome");
        assertEquals(1, attempts.get(), "one fetch for both callers");
    }

    /** The threads of {@link #caller}, by the outcome they complete. */
    private final Map<CompletableFuture<?>, Thread> callers = new ConcurrentHashMap<>();

    /**
     * Calls {@code get} on a thread of its own; the future holds its outcome, a failure included.
     */
    private CompletableFuture<Optional<S3Signer.Credentials>> caller(S3Credentials credentials) {
        CompletableFuture<Optional<S3Signer.Credentials>> outcome = new CompletableFuture<>();
        Thread thread = new Thread(() -> {
            try {
                outcome.complete(credentials.get());
            } catch (IOException | RuntimeException e) {
                outcome.completeExceptionally(e);
            }
        }, "credentials-caller");
        callers.put(outcome, thread);
        thread.start();
        return outcome;
    }

    /**
     * Waits until a caller is parked on the fetch in flight.
     */
    private void awaitWaiting(CompletableFuture<?> caller) throws InterruptedException {
        Thread thread = callers.get(caller);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.getState() != Thread.State.WAITING) {
            assertTrue(System.nanoTime() < deadline, "the caller waits for the fetch in flight: " + thread.getState());
            thread.join(10);
        }
    }

    /**
     * An interrupt of the thread that fetches is its own: it is not kept as the fetch's failure, and a caller waiting
     * for that fetch fetches again and gets credentials.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aFetchersInterruptIsNotSharedWithItsWaiters() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        S3Credentials.Refreshing refreshing = new S3Credentials.Refreshing("test", () -> {
            if (calls.incrementAndGet() == 1) {
                entered.countDown();
                try {
                    new CountDownLatch(1).await(); // hangs until its thread is interrupted
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("test: interrupted");
                }
            }
            return new S3Credentials.Fetched(new S3Signer.Credentials("T", "s", "t"), clock.instant().plus(Duration.ofHours(1)));
        }, clock);
        CompletableFuture<Optional<S3Signer.Credentials>> fetcher = caller(refreshing);
        assertTrue(entered.await(10, TimeUnit.SECONDS), "the first caller fetches");
        CompletableFuture<Optional<S3Signer.Credentials>> waiter = caller(refreshing);
        awaitWaiting(waiter);
        callers.get(fetcher).interrupt();
        ExecutionException interrupted = assertThrows(ExecutionException.class, () -> fetcher.get(10, TimeUnit.SECONDS));
        assertInstanceOf(InterruptedIOException.class, interrupted.getCause(), "the fetcher's own interrupt");
        assertEquals("T", waiter.get(10, TimeUnit.SECONDS).orElseThrow().accessKeyId(), "the waiter fetches again");
        assertEquals("T", refreshing.get().orElseThrow().accessKeyId(), "no failure was kept");
        assertEquals(2, calls.get());
    }

    /**
     * A refusal stays a refusal, which the client does not retry: for a caller waiting for the fetch, and for a call
     * while the failure is kept.
     *
     * @throws Exception if the test fails unexpectedly
     */
    @Test
    void aRefusalStaysARefusalForEveryCaller() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        S3Credentials.Refreshing refreshing = new S3Credentials.Refreshing("test", () -> {
            calls.incrementAndGet();
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new S3Credentials.RefusedException("test: refused");
        }, clock);
        CompletableFuture<Optional<S3Signer.Credentials>> fetcher = caller(refreshing);
        assertTrue(entered.await(10, TimeUnit.SECONDS), "the first caller fetches");
        CompletableFuture<Optional<S3Signer.Credentials>> waiter = caller(refreshing);
        awaitWaiting(waiter);
        release.countDown();
        for (CompletableFuture<Optional<S3Signer.Credentials>> caller : List.of(fetcher, waiter)) {
            ExecutionException failed = assertThrows(ExecutionException.class, () -> caller.get(10, TimeUnit.SECONDS));
            assertInstanceOf(S3Credentials.RefusedException.class, failed.getCause());
        }
        assertThrows(S3Credentials.RefusedException.class, refreshing::get, "the kept failure");
        assertEquals(1, calls.get(), "one fetch");
    }

    /**
     * Credentials that live less than the refresh margin, as a credential_process may give, are kept for part of their
     * life, not fetched again by every request.
     */
    @Test
    void shortLivedCredentialsAreNotFetchedByEveryCall() throws IOException {
        AtomicInteger fetches = new AtomicInteger();
        S3Credentials.Refreshing refreshing = new S3Credentials.Refreshing("test", () -> {
            fetches.incrementAndGet();
            return new S3Credentials.Fetched(new S3Signer.Credentials("T", "s", "t"), clock.instant().plus(Duration.ofMinutes(4)));
        }, clock);
        refreshing.get();
        refreshing.get();
        clock.add(Duration.ofSeconds(30));
        refreshing.get();
        assertEquals(1, fetches.get(), "credentials valid for 4 minutes are kept for a while");
    }

    @Test
    void theRegionIsFoundAsTheSdksFindIt() throws IOException {
        variables.put("AWS_EC2_METADATA_DISABLED", "true");
        S3Credentials.Sources sources = new S3Credentials.Sources(environment(), "x", http, clock);
        assertEquals("eu-north-1", S3Endpoints.region(" eu-north-1 ", environment(), sources));
        String message = assertThrows(IOException.class, () -> S3Endpoints.region(null, environment(), sources)).getMessage();
        assertTrue(message.contains("No region"), message);
        file(".aws/config", "[default]\nregion = ap-south-1\n");
        assertEquals("ap-south-1", S3Endpoints.region(null, environment(), sources));
        variables.put("AWS_REGION", "us-west-2");
        assertEquals("us-west-2", S3Endpoints.region(null, environment(), sources));
        properties.put("aws.region", "eu-central-1");
        assertEquals("eu-central-1", S3Endpoints.region(null, environment(), sources));
    }

    @Test
    void theProfileFilesAreReadAsTheCliReadsThem() {
        Map<String, Map<String, String>> config = AwsProfiles.parse(List.of("# comment", "[default]", "Region = eu-north-1 ; note",
                "[profile x]", "key=a=b", "nested =", "  sub = 1", "[services s]", "s3 = x", "[ profile  y ]", "k = v", "[broken",
                "orphan = 1"), true);
        assertEquals(Map.of("region", "eu-north-1"), config.get("default"));
        assertEquals(Map.of("key", "a=b", "nested", ""), config.get("x"));
        assertEquals(Map.of("k", "v"), config.get("y"));
        assertFalse(config.containsKey("services s"));
        Map<String, Map<String, String>> credentials = AwsProfiles.parse(List.of("[profile x]", "a = 1"), false);
        assertEquals(Map.of("a", "1"), credentials.get("profile x"), "the credentials file names profiles bare");
    }

    @Test
    void theEnvironmentsPaths() {
        AwsEnvironment environment = environment();
        assertEquals(home.resolve(".aws/credentials"), environment.credentialsFile());
        assertEquals(home.resolve(".aws/config"), environment.configFile());
        assertEquals(home, environment.path("~"));
        assertEquals(Path.of("/abs"), environment.path("/abs"));
        assertEquals("default", environment.profileName());
        properties.put("aws.profile", "p");
        assertEquals("p", environment.profileName());
        assertTrue(environment.instanceMetadataEnabled());
        properties.put("aws.disableEc2Metadata", "TRUE");
        assertFalse(environment.instanceMetadataEnabled());
        assertEquals(Path.of(System.getProperty("user.home")), AwsEnvironment.system().home());
    }

    /**
     * A clock the test moves.
     */
    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void add(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}

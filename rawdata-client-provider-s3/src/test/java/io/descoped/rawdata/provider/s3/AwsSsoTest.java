package io.descoped.rawdata.provider.s3;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Profiles that sign in with IAM Identity Center: the cached token, its refresh through SSO-OIDC and the exchange for
 * role credentials, against the JDK's HTTP server playing the SSO portal and SSO-OIDC.
 */
class AwsSsoTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-11-29T12:00:00Z");
    private static final Instant ROLE_EXPIRES = NOW.plus(Duration.ofHours(1));
    private static final String SESSION_CONFIG = """
            [profile dev]
            sso_session = my-sso
            sso_account_id = 111122223333
            sso_role_name = Reader
            region = eu-north-1
            [sso-session my-sso]
            sso_start_url = https://d-abc.awsapps.com/start
            sso_region = eu-west-1
            sso_registration_scopes = sso:account:access
            """;

    @TempDir
    Path home;

    private final Map<String, String> variables = new HashMap<>();
    private final S3CredentialsTest.MutableClock clock = new S3CredentialsTest.MutableClock(NOW);
    private final S3Http http = S3Http.urlConnection(null);
    private final AtomicReference<String> issued = new AtomicReference<>("fresh-token");
    private FakeServer server;

    @BeforeEach
    void start() {
        server = new FakeServer(r -> {
            if (r.path().equals("/oidc/token")) {
                return FakeServer.Answer.of(200, "{\"accessToken\":\"" + issued.get() + "\",\"expiresIn\":28800,"
                        + "\"refreshToken\":\"rotated-refresh\",\"tokenType\":\"Bearer\"}");
            }
            return FakeServer.Answer.of(200, "{\"roleCredentials\":{\"accessKeyId\":\"ASIASSO\",\"secretAccessKey\":\"s\","
                    + "\"sessionToken\":\"t\",\"expiration\":" + ROLE_EXPIRES.toEpochMilli() + "}}");
        });
        variables.put("AWS_ENDPOINT_URL_SSO", server.uri() + "/sso");
        variables.put("AWS_ENDPOINT_URL_SSO_OIDC", server.uri() + "/oidc/");
    }

    @AfterEach
    void close() {
        http.close();
        server.close();
    }

    private AwsEnvironment environment() {
        return new AwsEnvironment(variables::get, name -> null, home);
    }

    private void file(String relative, String content) throws IOException {
        Path file = home.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private Path cache(String key, String json) throws IOException {
        String relative = ".aws/sso/cache/" + AwsSso.sha1Hex(key) + ".json";
        file(relative, json);
        return home.resolve(relative);
    }

    private static String token(String accessToken, Instant expires, boolean refreshable) {
        String refresh = refreshable ? ",\"refreshToken\":\"r1\",\"clientId\":\"c\",\"clientSecret\":\"cs\","
                + "\"registrationExpiresAt\":\"2027-01-01T00:00:00Z\"" : "";
        return "{\"startUrl\":\"https://d-abc.awsapps.com/start\",\"region\":\"eu-west-1\",\"accessToken\":\"" + accessToken
                + "\",\"expiresAt\":\"" + expires + "\"" + refresh + "}";
    }

    private S3Credentials profile(String name) {
        return S3Credentials.of("profile", key -> key.equals("s3.profile") ? name : null, environment(), "eu-north-1", http,
                clock);
    }

    @Test
    void theCacheFileIsNamedByTheSha1OfTheSessionOrStartUrl() {
        // values from Python's hashlib, as the AWS CLI names them
        assertEquals("0ad374308c5a4e22f723adf10145eafad7c4031c", AwsSso.sha1Hex("my-sso"));
        assertEquals("22f00c6461897f7c3e293d9d99f86e5efed957dd", AwsSso.sha1Hex("https://d-abc.awsapps.com/start"));
    }

    /**
     * A valid cached token is exchanged for the role's credentials, which are kept until shortly before they expire.
     */
    @Test
    void aValidTokenIsExchangedForTheRolesCredentials() throws IOException {
        file(".aws/config", SESSION_CONFIG);
        cache("my-sso", token("cached-token", NOW.plus(Duration.ofHours(4)), true));
        S3Credentials sso = profile("dev");
        assertEquals(new S3Signer.Credentials("ASIASSO", "s", "t"), sso.get().orElseThrow());
        FakeServer.Received exchange = server.last();
        assertEquals("GET", exchange.method());
        assertEquals("/sso/federation/credentials", exchange.path(), "an endpoint's path is kept");
        assertTrue(exchange.query().contains("account_id=111122223333") && exchange.query().contains("role_name=Reader"),
                exchange.query());
        assertEquals("cached-token", exchange.header("x-amz-sso_bearer_token"));
        assertFalse(exchange.headers().containsKey("authorization"), "the portal's call is not signed");
        sso.get();
        assertEquals(1, server.received().size(), "kept, not fetched again");
        assertTrue(sso.toString().contains("Reader") && !sso.toString().contains("cached-token"), sso.toString());
    }

    /**
     * Within five minutes of expiring, a session's token is refreshed with SSO-OIDC, and the cache is written back.
     */
    @Test
    void aSessionsTokenIsRefreshedAndWrittenBack() throws IOException {
        file(".aws/config", SESSION_CONFIG);
        Path cache = cache("my-sso", token("old-token", NOW.plus(Duration.ofMinutes(2)), true));
        assertEquals("ASIASSO", profile("dev").get().orElseThrow().accessKeyId());
        List<FakeServer.Received> received = server.received();
        assertEquals("/oidc/token", received.get(0).path());
        JsonNode request = JSON.readTree(received.get(0).body());
        assertEquals("refresh_token", request.path("grantType").asText());
        assertEquals("r1", request.path("refreshToken").asText());
        assertEquals("c", request.path("clientId").asText());
        assertEquals("fresh-token", received.get(1).header("x-amz-sso_bearer_token"));
        JsonNode written = JSON.readTree(Files.readAllBytes(cache));
        assertEquals("fresh-token", written.path("accessToken").asText());
        assertEquals("2026-11-29T20:00:00Z", written.path("expiresAt").asText());
        assertEquals("rotated-refresh", written.path("refreshToken").asText());
        assertEquals("https://d-abc.awsapps.com/start", written.path("startUrl").asText(), "the other fields are kept");
        try (var files = Files.list(cache.getParent())) {
            assertEquals(1, files.count(), "no temporary file left");
        }
        if (Files.getFileStore(cache).supportsFileAttributeView(PosixFileAttributeView.class)) {
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(cache),
                    "the refresh token and client secret stay the owner's");
        }
    }

    /**
     * A token that cannot be refreshed is used while it is valid; once it has expired, the profile is refused with
     * the login to run.
     */
    @Test
    void anExpiredTokenThatCannotBeRefreshedAsksForALogin() throws IOException {
        file(".aws/config", SESSION_CONFIG);
        cache("my-sso", token("cached-token", NOW.plus(Duration.ofMinutes(2)), false));
        assertEquals("ASIASSO", profile("dev").get().orElseThrow().accessKeyId(), "still valid, not refreshable");
        clock.add(Duration.ofMinutes(3));
        String message = assertThrows(S3Credentials.RefusedException.class, () -> profile("dev").get()).getMessage();
        assertTrue(message.contains("aws sso login --sso-session my-sso"), message);

        cache("my-sso", token("cached-token", NOW, true));
        server.handler(r -> FakeServer.Answer.of(400, "{\"error\":\"invalid_grant\"}"));
        message = assertThrows(S3Credentials.RefusedException.class, () -> profile("dev").get()).getMessage();
        assertTrue(message.contains("expired"), message);
    }

    /**
     * The older form keeps everything in the profile and caches the token under the start URL; it is never refreshed.
     */
    @Test
    void theOlderFormUsesTheStartUrlsCache() throws IOException {
        file(".aws/config", """
                [profile legacy]
                sso_start_url = https://d-abc.awsapps.com/start
                sso_region = eu-west-1
                sso_account_id = 111122223333
                sso_role_name = Reader
                """);
        cache("https://d-abc.awsapps.com/start", token("legacy-token", NOW.plus(Duration.ofHours(1)), false));
        assertEquals("ASIASSO", profile("legacy").get().orElseThrow().accessKeyId());
        assertEquals("legacy-token", server.last().header("x-amz-sso_bearer_token"));
        clock.add(Duration.ofHours(2));
        String message = assertThrows(S3Credentials.RefusedException.class, () -> profile("legacy").get()).getMessage();
        assertTrue(message.contains("aws sso login --profile legacy"), message);
    }

    /**
     * The default chain takes an SSO profile named by AWS_PROFILE.
     */
    @Test
    void theDefaultChainTakesAnSsoProfile() throws IOException {
        file(".aws/config", SESSION_CONFIG);
        cache("my-sso", token("cached-token", NOW.plus(Duration.ofHours(4)), true));
        variables.put("AWS_PROFILE", "dev");
        variables.put("AWS_EC2_METADATA_DISABLED", "true");
        S3Credentials chain = S3Credentials.of("default", key -> null, environment(), "eu-north-1", http, clock);
        assertEquals("ASIASSO", chain.get().orElseThrow().accessKeyId());
    }

    /**
     * Without a login, with a token the portal refuses, or with settings missing, the profile is refused by name.
     */
    @Test
    void whatIsMissingOrRefusedIsNamed() throws IOException {
        file(".aws/config", SESSION_CONFIG);
        String message = assertThrows(S3Credentials.RefusedException.class, () -> profile("dev").get()).getMessage();
        assertTrue(message.contains("no SSO token") && message.contains("aws sso login --sso-session my-sso"), message);

        cache("my-sso", token("revoked", NOW.plus(Duration.ofHours(4)), true));
        server.handler(r -> FakeServer.Answer.of(401, "{\"message\":\"Session token not found or invalid\"}"));
        message = assertThrows(S3Credentials.RefusedException.class, () -> profile("dev").get()).getMessage();
        assertTrue(message.contains("refused") && message.contains("401"), message);

        file(".aws/config", SESSION_CONFIG.replace("sso_role_name = Reader\n", ""));
        message = assertThrows(S3Credentials.RefusedException.class, () -> profile("dev").get()).getMessage();
        assertTrue(message.contains("sso_role_name"), message);

        file(".aws/config", SESSION_CONFIG.replace("sso_region = eu-west-1\n", ""));
        message = assertThrows(S3Credentials.RefusedException.class, () -> profile("dev").get()).getMessage();
        assertTrue(message.contains("sso_region") && message.contains("sso-session 'my-sso'"), message);

        file(".aws/config", SESSION_CONFIG.replace("[profile dev]\n", "[profile dev]\nsso_start_url = https://other/start\n"));
        message = assertThrows(S3Credentials.RefusedException.class, () -> profile("dev").get()).getMessage();
        assertTrue(message.contains("other than its sso-session"), message);
    }

    /**
     * Older CLIs wrote the zone as {@code UTC}; a cache without a time, with a bad one or not an object is refused; a
     * client registration that expired is not refreshed; the portal's or SSO-OIDC's server errors are failures to
     * retry, not refusals.
     */
    @Test
    void theCacheAndTheEndpointsEdges() throws IOException {
        file(".aws/config", SESSION_CONFIG);
        cache("my-sso", "{\"accessToken\":\"utc\",\"expiresAt\":\"2026-11-29T16:00:00UTC\"}");
        assertEquals("ASIASSO", profile("dev").get().orElseThrow().accessKeyId());
        assertEquals("utc", server.last().header("x-amz-sso_bearer_token"));

        for (String broken : List.of("{\"accessToken\":\"x\"}", "{\"accessToken\":\"x\",\"expiresAt\":\"tomorrow\"}", "[]")) {
            cache("my-sso", broken);
            String message = assertThrows(S3Credentials.RefusedException.class, () -> profile("dev").get()).getMessage();
            assertTrue(message.contains("aws sso login"), message);
        }

        cache("my-sso", token("old", NOW.plus(Duration.ofMinutes(1)), true).replace("2027-01-01T00:00:00Z", "2026-11-01T00:00:00Z"));
        assertEquals("ASIASSO", profile("dev").get().orElseThrow().accessKeyId());
        assertEquals("old", server.last().header("x-amz-sso_bearer_token"), "the registration expired: not refreshed");

        cache("my-sso", token("old", NOW, true));
        server.handler(r -> FakeServer.Answer.of(500, "{}"));
        IOException failed = assertThrows(IOException.class, () -> profile("dev").get());
        assertFalse(failed instanceof S3Credentials.RefusedException, "a server error is retried, not refused");
        server.handler(r -> FakeServer.Answer.of(429, "{}"));
        failed = assertThrows(IOException.class, () -> profile("dev").get());
        assertFalse(failed instanceof S3Credentials.RefusedException, "a throttled refresh is retried, not a login");
        server.handler(r -> FakeServer.Answer.of(200, r.path().equals("/oidc/token") ? "{\"tokenType\":\"Bearer\"}" : "{}"));
        assertThrows(S3Credentials.RefusedException.class, () -> profile("dev").get(), "no token in the answer: a login");

        cache("my-sso", token("soon", NOW.plus(Duration.ofMinutes(2)), true));
        server.handler(r -> r.path().equals("/oidc/token") ? FakeServer.Answer.of(500, "{}")
                : FakeServer.Answer.of(200, "{\"roleCredentials\":{\"accessKeyId\":\"B\",\"secretAccessKey\":\"s\",\"expiration\":"
                + ROLE_EXPIRES.toEpochMilli() + "}}"));
        assertEquals("B", profile("dev").get().orElseThrow().accessKeyId(), "SSO-OIDC down: the valid token is used");
        assertEquals("soon", server.last().header("x-amz-sso_bearer_token"));

        cache("my-sso", token("valid", NOW.plus(Duration.ofHours(4)), true));
        server.handler(r -> FakeServer.Answer.of(503, "{}"));
        failed = assertThrows(IOException.class, () -> profile("dev").get());
        assertFalse(failed instanceof S3Credentials.RefusedException);
        server.handler(r -> FakeServer.Answer.of(200, "{\"roleCredentials\":{}}"));
        assertThrows(S3Credentials.RefusedException.class, () -> profile("dev").get());
        server.handler(r -> FakeServer.Answer.of(200, "{\"roleCredentials\":{\"accessKeyId\":\"A\",\"secretAccessKey\":\"s\","
                + "\"expiration\":" + ROLE_EXPIRES.toEpochMilli() + "}}"));
        assertEquals(new S3Signer.Credentials("A", "s", null), profile("dev").get().orElseThrow());
    }

    /**
     * A refreshed token is used even when the cache cannot be written back (a read-only home).
     */
    @Test
    void aRefreshedTokenIsUsedWhenTheCacheCannotBeWritten() throws IOException {
        file(".aws/config", SESSION_CONFIG);
        Path cache = cache("my-sso", token("old", NOW, true));
        org.junit.jupiter.api.Assumptions.assumeTrue(cache.getParent().toFile().setWritable(false), "a read-only folder");
        try {
            assertEquals("ASIASSO", profile("dev").get().orElseThrow().accessKeyId());
            assertEquals("fresh-token", server.last().header("x-amz-sso_bearer_token"));
        } finally {
            cache.getParent().toFile().setWritable(true);
        }
    }

    /**
     * Hardening as the SDKs do: a profile's sso_region must be its session's; a cache or an answer that is not JSON is
     * refused or failed without quoting it (it may hold a token); a long error answer is cut short in the message.
     */
    @Test
    void whatTheSdksCheckIsChecked() throws IOException {
        file(".aws/config", SESSION_CONFIG.replace("[profile dev]\n", "[profile dev]\nsso_region = us-east-1\n"));
        String message = assertThrows(S3Credentials.RefusedException.class, () -> profile("dev").get()).getMessage();
        assertTrue(message.contains("sso_region other than"), message);
        file(".aws/config", SESSION_CONFIG.replace("[profile dev]\n", "[profile dev]\nsso_region = EU-WEST-1\n"));
        cache("my-sso", token("t", NOW.plus(Duration.ofHours(4)), true));
        assertEquals("ASIASSO", profile("dev").get().orElseThrow().accessKeyId(), "the same region in another case");

        file(".aws/config", SESSION_CONFIG);
        cache("my-sso", "{\"accessToken\": aoaSECRETTOKENVALUE123}");
        message = assertThrows(S3Credentials.RefusedException.class, () -> profile("dev").get()).getMessage();
        assertTrue(message.contains("aws sso login") && !message.contains("SECRET"), message);

        cache("my-sso", token("t", NOW.plus(Duration.ofHours(4)), true));
        server.handler(r -> FakeServer.Answer.of(200, "roleCredentials: SECRETVALUE"));
        message = assertThrows(IOException.class, () -> profile("dev").get()).getMessage();
        assertTrue(message.contains("no JSON") && !message.contains("SECRET"), message);

        server.handler(r -> FakeServer.Answer.of(500, "x".repeat(5_000)));
        message = assertThrows(IOException.class, () -> profile("dev").get()).getMessage();
        assertTrue(message.length() < 600, "cut short: " + message.length());
    }

    /**
     * A refresh that finds the cache gone (aws sso logout removed it meanwhile) does not write it back.
     */
    @Test
    void aLogoutIsNotUndoneByARefresh() throws IOException {
        file(".aws/config", SESSION_CONFIG);
        Path cache = cache("my-sso", token("old", NOW.plus(Duration.ofMinutes(2)), true));
        server.handler(r -> {
            if (r.path().equals("/oidc/token")) {
                try {
                    Files.delete(cache); // the logout, while the refresh is in flight
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                return FakeServer.Answer.of(200, "{\"accessToken\":\"new\",\"expiresIn\":3600}");
            }
            return FakeServer.Answer.of(200, "{\"roleCredentials\":{\"accessKeyId\":\"A\",\"secretAccessKey\":\"s\","
                    + "\"expiration\":" + ROLE_EXPIRES.toEpochMilli() + "}}");
        });
        assertEquals("A", profile("dev").get().orElseThrow().accessKeyId());
        assertFalse(Files.exists(cache), "the logout stands");
    }

    @Test
    void theHomeFolderIsFoundAsTheSdksFindIt() {
        Map<String, String> windows = Map.of("os.name", "Windows 11", "user.home", "C:\\jvm");
        assertEquals(Path.of("/home/me"), AwsEnvironment.home(Map.of("HOME", "/home/me")::get, Map.of("user.home", "/jvm")::get));
        assertEquals(Path.of("/jvm"), AwsEnvironment.home(Map.<String, String>of()::get, Map.of("user.home", "/jvm")::get));
        assertEquals(Path.of("/jvm"), AwsEnvironment.home(Map.of("HOME", "bad\u0000path")::get, Map.of("user.home", "/jvm")::get),
                "a HOME that is no path falls back");
        assertEquals(Path.of("C:\\Users\\me"), AwsEnvironment.home(Map.of("USERPROFILE", "C:\\Users\\me")::get, windows::get));
        assertEquals(Path.of("D:\\me"), AwsEnvironment.home(Map.of("HOMEDRIVE", "D:", "HOMEPATH", "\\me")::get, windows::get));
        assertEquals(Path.of("C:\\jvm"), AwsEnvironment.home(Map.<String, String>of()::get, windows::get));
    }

    /**
     * {@code [sso-session]} sections are read from the config file only, apart from the profiles.
     */
    @Test
    void ssoSessionsAreReadApartFromProfiles() throws IOException {
        file(".aws/config", SESSION_CONFIG);
        file(".aws/credentials", "[sso-session my-sso]\naws_access_key_id = X\n");
        AwsProfiles profiles = AwsProfiles.read(environment());
        assertEquals("eu-west-1", profiles.ssoSession("my-sso").orElseThrow().get("sso_region"));
        assertTrue(profiles.profile("my-sso").isEmpty());
        assertTrue(profiles.profile("sso-session my-sso").isPresent(), "in the credentials file, a profile like any");
        assertTrue(profiles.ssoSession("none").isEmpty());
    }
}

package io.descoped.rawdata.provider.gcs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The credentials of people who sign in through their organisation: a workforce identity federation user, and a
 * service account impersonated by a user, against a local server playing Google's STS, token endpoint and IAM
 * Credentials.
 */
class GcsFederatedCredentialsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @TempDir
    Path folder;

    private final MutableClock clock = new MutableClock();

    private static Map<String, String> form(String body) {
        return Arrays.stream(body.split("&")).map(field -> field.split("=", 2))
                .collect(Collectors.toMap(f -> URLDecoder.decode(f[0], StandardCharsets.UTF_8),
                        f -> URLDecoder.decode(f[1], StandardCharsets.UTF_8)));
    }

    private Path write(String name, JsonNode json) throws IOException {
        return Files.write(folder.resolve(name), JSON.writeValueAsBytes(json));
    }

    private static ObjectNode workforceUser(String tokenUrl) {
        return JSON.createObjectNode().put("type", "external_account_authorized_user")
                .put("audience", "//iam.googleapis.com/locations/global/workforcePools/pool/providers/entra")
                .put("client_id", "wf-client").put("client_secret", "wf-secret").put("refresh_token", "wf-refresh-1")
                .put("token_url", tokenUrl).put("token_info_url", "https://sts.googleapis.com/v1/introspect");
    }

    /**
     * A workforce user's refresh token is exchanged at STS with the client in HTTP Basic; a rotated refresh token is
     * used for the next exchange.
     */
    @Test
    void aWorkforceUserExchangesItsRefreshTokenAtSts() throws IOException {
        AtomicInteger issued = new AtomicInteger();
        try (LocalHttp sts = new LocalHttp(request -> {
            Map<String, String> form = form(request.body());
            String expected = issued.get() == 0 ? "wf-refresh-1" : "wf-refresh-2";
            boolean valid = "refresh_token".equals(form.get("grant_type")) && expected.equals(form.get("refresh_token"))
                    && ("Basic " + Base64.getEncoder().encodeToString("wf-client:wf-secret".getBytes(StandardCharsets.UTF_8)))
                    .equals(request.header("Authorization"));
            return valid ? LocalHttp.Response.json(200, "{\"access_token\":\"federated-" + issued.incrementAndGet()
                    + "\",\"expires_in\":3600,\"refresh_token\":\"wf-refresh-2\",\"token_type\":\"Bearer\"}")
                    : LocalHttp.Response.json(400, "{\"error\":\"invalid_grant\"}");
        })) {
            GcsCredentials credentials = GcsCredentials.fromFile(write("wf.json", workforceUser(sts.root() + "/v1/oauthtoken")),
                    HTTP, clock);
            assertEquals(Optional.of("Bearer federated-1"), credentials.authorization());
            assertEquals(Optional.of("Bearer federated-1"), credentials.authorization(), "kept");
            clock.now = clock.now.plus(Duration.ofHours(1));
            assertEquals(Optional.of("Bearer federated-2"), credentials.authorization(), "the rotated refresh token was used");
            assertFalse(credentials.toString().contains("secret") || credentials.toString().contains("refresh"),
                    credentials.toString());
        }
    }

    /**
     * Without a client in the file, the exchange goes without HTTP Basic; a refused refresh token is not retried; a
     * token_url in clear text is refused when the file is read.
     */
    @Test
    void aWorkforceUserWithoutAClientOrRefused() throws IOException {
        try (LocalHttp sts = new LocalHttp(request -> request.header("Authorization") == null
                ? LocalHttp.Response.json(200, "{\"access_token\":\"public\",\"expires_in\":3600}")
                : LocalHttp.Response.json(400, "{}"))) {
            ObjectNode file = workforceUser(sts.root() + "/v1/oauthtoken");
            file.remove("client_secret"); // a client id without its secret: no HTTP Basic, as Google's libraries
            assertEquals(Optional.of("Bearer public"), GcsCredentials.fromFile(write("public.json", file), HTTP, clock).authorization());
        }
        try (LocalHttp sts = new LocalHttp(request -> LocalHttp.Response.json(400, "{\"error\":\"invalid_grant\"}"))) {
            GcsCredentials refused = GcsCredentials.fromFile(write("wf.json", workforceUser(sts.root() + "/t")), HTTP, clock);
            assertThrows(GcsCredentials.RefusedException.class, refused::authorization);
        }
        Path clear = write("clear.json", workforceUser("http://sts.example.com/v1/oauthtoken"));
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> GcsCredentials.fromFile(clear, HTTP));
        assertTrue(refused.getMessage().contains("token_url") && refused.getMessage().contains("not https"), refused.getMessage());
    }

    private static ObjectNode impersonating(String iam, ObjectNode source) {
        ObjectNode file = JSON.createObjectNode().put("type", "impersonated_service_account")
                .put("service_account_impersonation_url",
                        iam + "/v1/projects/-/serviceAccounts/reader@project.iam.example:generateAccessToken");
        file.putArray("delegates").add("projects/-/serviceAccounts/hop@project.iam.example");
        file.set("source_credentials", source);
        return file;
    }

    /**
     * An impersonated service account: the user's token asks IAM Credentials for the account's token, for the storage
     * scope, through the delegates; it is kept until shortly before its expireTime.
     */
    @Test
    void aServiceAccountIsImpersonatedWithTheUsersToken() throws IOException {
        AtomicInteger generated = new AtomicInteger();
        try (LocalHttp google = new LocalHttp(request -> {
            if (request.path().equals("/token")) {
                return LocalHttp.Response.json(200, "{\"access_token\":\"user-token\",\"expires_in\":3600}");
            }
            JsonNode body;
            try {
                body = JSON.readTree(request.body());
            } catch (IOException e) {
                return LocalHttp.Response.json(400, "{}");
            }
            boolean valid = "Bearer user-token".equals(request.header("Authorization"))
                    && request.path().endsWith("/serviceAccounts/reader@project.iam.example:generateAccessToken")
                    && GcsCredentials.SCOPE.equals(body.path("scope").path(0).asText())
                    && "projects/-/serviceAccounts/hop@project.iam.example".equals(body.path("delegates").path(0).asText())
                    && "3600s".equals(body.path("lifetime").asText());
            return valid ? LocalHttp.Response.json(200, "{\"accessToken\":\"sa-token-" + generated.incrementAndGet()
                    + "\",\"expireTime\":\"2026-11-18T13:00:00Z\"}") : LocalHttp.Response.json(403, "{\"error\":{\"code\":403}}");
        })) {
            ObjectNode user = JSON.createObjectNode().put("type", "authorized_user").put("client_id", "c")
                    .put("client_secret", "s").put("refresh_token", "r").put("token_uri", google.root() + "/token");
            GcsCredentials credentials = GcsCredentials.fromFile(write("imp.json", impersonating(google.root(), user)), HTTP, clock);
            assertEquals(Optional.of("Bearer sa-token-1"), credentials.authorization());
            clock.now = clock.now.plus(Duration.ofMinutes(50));
            assertEquals(Optional.of("Bearer sa-token-1"), credentials.authorization(), "kept until five minutes before");
            clock.now = clock.now.plus(Duration.ofMinutes(6));
            assertEquals(Optional.of("Bearer sa-token-2"), credentials.authorization());
            assertEquals("service account reader@project.iam.example impersonated by gcloud user credentials",
                    credentials.toString());
        }
    }

    /**
     * IAM refusing the impersonation is a refusal; an answer without a token or a readable expireTime is a failure;
     * a file without source credentials, or impersonating through another impersonation, is refused when read.
     */
    @Test
    void anImpersonationsFailures() throws IOException {
        ObjectNode user = JSON.createObjectNode().put("type", "authorized_user").put("client_id", "c")
                .put("client_secret", "s").put("refresh_token", "r");
        for (String answer : new String[]{"403", "{\"accessToken\":\"x\"}", "{\"accessToken\":\"x\",\"expireTime\":\"soon\"}"}) {
            try (LocalHttp google = new LocalHttp(request -> request.path().equals("/token")
                    ? LocalHttp.Response.json(200, "{\"access_token\":\"user-token\",\"expires_in\":3600}")
                    : answer.equals("403") ? LocalHttp.Response.json(403, "{}") : LocalHttp.Response.json(200, answer))) {
                user.put("token_uri", google.root() + "/token");
                GcsCredentials credentials = GcsCredentials.fromFile(write("imp.json", impersonating(google.root(), user)), HTTP, clock);
                IOException failed = assertThrows(IOException.class, credentials::authorization);
                assertEquals(answer.equals("403"), failed instanceof GcsCredentials.RefusedException, failed.toString());
            }
        }
        ObjectNode noSource = impersonating("https://iamcredentials.googleapis.com", user);
        noSource.remove("source_credentials");
        Path file = write("nosource.json", noSource);
        assertThrows(IllegalArgumentException.class, () -> GcsCredentials.fromFile(file, HTTP));
        Path nested = write("nested.json", impersonating("https://iamcredentials.googleapis.com",
                impersonating("https://iamcredentials.googleapis.com", user)));
        assertThrows(IllegalArgumentException.class, () -> GcsCredentials.fromFile(nested, HTTP));
        Path clear = write("clear.json", impersonating("http://iam.example.com", user));
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> GcsCredentials.fromFile(clear, HTTP));
        assertTrue(refused.getMessage().contains("service_account_impersonation_url"), refused.getMessage());
    }

    /**
     * When IAM refuses the source's token (401: revoked, or the clock is off), the source is asked for a new token and
     * the impersonation tried once more, instead of failing with the refused token until it expires.
     */
    @Test
    void aRefusedSourceTokenIsReplacedOnce() throws IOException {
        AtomicInteger userTokens = new AtomicInteger();
        try (LocalHttp google = new LocalHttp(request -> {
            if (request.path().equals("/token")) {
                return LocalHttp.Response.json(200, "{\"access_token\":\"user-" + userTokens.incrementAndGet()
                        + "\",\"expires_in\":3600}");
            }
            return "Bearer user-1".equals(request.header("Authorization"))
                    ? LocalHttp.Response.json(401, "{\"error\":{\"code\":401}}")
                    : LocalHttp.Response.json(200, "{\"accessToken\":\"sa\",\"expireTime\":\"2026-11-18T11:00:00Z\"}");
        })) {
            ObjectNode user = JSON.createObjectNode().put("type", "authorized_user").put("client_id", "c")
                    .put("client_secret", "s").put("refresh_token", "r").put("token_uri", google.root() + "/token");
            GcsCredentials credentials = GcsCredentials.fromFile(write("imp.json", impersonating(google.root(), user)), HTTP, clock);
            assertEquals(Optional.of("Bearer sa"), credentials.authorization());
            assertEquals(2, userTokens.get(), "the refused user token was replaced");
            // an expireTime already past gives no negative lifetime: the next call fetches again, it does not fail
            assertEquals(Optional.of("Bearer sa"), credentials.authorization());
        }
    }

    /**
     * An unknown type is refused, naming every type the provider reads.
     */
    @Test
    void anUnknownTypeNamesTheSupportedOnes() throws IOException {
        Path file = write("aws.json", JSON.createObjectNode().put("type", "external_account"));
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> GcsCredentials.fromFile(file, HTTP));
        assertTrue(refused.getMessage().contains("external_account_authorized_user")
                && refused.getMessage().contains("impersonated_service_account"), refused.getMessage());
    }
}

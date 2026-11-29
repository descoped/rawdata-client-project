package io.descoped.rawdata.provider.s3;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

/**
 * Credentials of a profile that signs in with IAM Identity Center (SSO), as the AWS SDKs get them: the access token
 * that {@code aws sso login} keeps in {@code ~/.aws/sso/cache}, exchanged for the role's credentials with the SSO
 * portal's {@code GetRoleCredentials}.
 * <p>
 * Two forms of profile, as in the AWS CLI:
 * <ul>
 *     <li>{@code sso_session = name}, with {@code sso_account_id} and {@code sso_role_name}, and a section
 *     {@code [sso-session name]} with {@code sso_start_url} and {@code sso_region}. The token is cached under the
 *     session's name, and refreshed with SSO-OIDC's {@code CreateToken} when it is within five minutes of expiring;
 *     the new token is written back to the cache, as the CLI and the SDKs do, so they all keep using it.</li>
 *     <li>the older form, {@code sso_start_url} and {@code sso_region} in the profile itself: the token is cached under
 *     the start URL and cannot be refreshed; once it expires, {@code aws sso login} is needed again.</li>
 * </ul>
 * The portal and SSO-OIDC are {@code portal.sso.<region>} and {@code oidc.<region>} of AWS's domain, or
 * {@code AWS_ENDPOINT_URL_SSO} and {@code AWS_ENDPOINT_URL_SSO_OIDC}. No token, secret or credential is logged or
 * shown.
 */
final class AwsSso implements S3Credentials.Source {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String ACCESS_TOKEN = "accessToken";
    private static final String EXPIRES_AT = "expiresAt";
    private static final String REFRESH_TOKEN = "refreshToken";
    private static final String SSO_REGION = "sso_region";
    private static final String SSO_START_URL = "sso_start_url";

    private final String profile;
    private final String session; // null for the older form
    private final String startUrl;
    private final String ssoRegion;
    private final String accountId;
    private final String roleName;
    private final AwsEnvironment environment;
    private final S3Http http;
    private final Clock clock;

    private AwsSso(String profile, String session, Map<String, String> settings, Map<String, String> properties,
                   AwsEnvironment environment, S3Http http, Clock clock) throws S3Credentials.RefusedException {
        this.profile = profile;
        this.session = session;
        this.startUrl = required(settings, SSO_START_URL);
        this.ssoRegion = required(settings, SSO_REGION);
        this.accountId = required(properties, "sso_account_id");
        this.roleName = required(properties, "sso_role_name");
        this.environment = environment;
        this.http = http;
        this.clock = clock;
    }

    /**
     * Whether a profile signs in with SSO.
     *
     * @param properties the profile's properties
     * @return true if it names an SSO session or start URL
     */
    static boolean uses(Map<String, String> properties) {
        return properties.containsKey("sso_session") || properties.containsKey(SSO_START_URL);
    }

    /**
     * The SSO source of a profile.
     *
     * @param profile    the profile's name
     * @param properties its properties
     * @param profiles   the shared files, for the {@code [sso-session]} section
     * @param environment where the token cache is
     * @param http       how the portal and SSO-OIDC are asked
     * @param clock      the clock that times the token
     * @return the source
     * @throws S3Credentials.RefusedException if the profile or its session lacks a setting
     */
    static AwsSso of(String profile, Map<String, String> properties, AwsProfiles profiles, AwsEnvironment environment,
                     S3Http http, Clock clock) throws S3Credentials.RefusedException {
        String session = properties.get("sso_session");
        if (session == null) {
            return new AwsSso(profile, null, properties, properties, environment, http, clock);
        }
        Map<String, String> settings = profiles.ssoSession(session).orElseThrow(() -> new S3Credentials.RefusedException(
                "Profile '" + profile + "' names sso_session '" + session + "', which has no [sso-session " + session
                        + "] section in " + environment.configFile()));
        String profileUrl = properties.get(SSO_START_URL);
        if (profileUrl != null && !profileUrl.equals(settings.get(SSO_START_URL))) {
            throw new S3Credentials.RefusedException("Profile '" + profile + "' has an sso_start_url other than its"
                    + " sso-session '" + session + "'s");
        }
        String profileRegion = properties.get(SSO_REGION);
        if (profileRegion != null && !profileRegion.equalsIgnoreCase(settings.get(SSO_REGION))) {
            throw new S3Credentials.RefusedException("Profile '" + profile + "' has an sso_region other than its"
                    + " sso-session '" + session + "'s");
        }
        return new AwsSso(profile, session, settings, properties, environment, http, clock);
    }

    private String required(Map<String, String> properties, String key) throws S3Credentials.RefusedException {
        String value = properties.get(key);
        if (value == null || value.isEmpty()) {
            throw new S3Credentials.RefusedException("Profile '" + profile + "' signs in with SSO but has no " + key
                    + (session == null ? "" : " (in it or its sso-session '" + session + "')"));
        }
        return value;
    }

    @Override
    public S3Credentials.Fetched fetch() throws IOException {
        String token = token();
        URI uri = endpoint("AWS_ENDPOINT_URL_SSO", "portal.sso.").resolve("federation/credentials?account_id="
                + S3Signer.encode(accountId, false) + "&role_name=" + S3Signer.encode(roleName, false));
        S3Http.Response response = http.send(new S3Http.Request("GET", uri, Map.of("x-amz-sso_bearer_token", token),
                null, TIMEOUT));
        if (response.status() == 401 || response.status() == 403) {
            throw new S3Credentials.RefusedException("The SSO portal refused profile '" + profile + "''s token for role "
                    + roleName + " in account " + accountId + " (" + response.status() + "); " + login());
        }
        if (response.status() != 200) {
            throw S3Credentials.Sources.failure("The SSO portal's GetRoleCredentials for profile '" + profile + "'",
                    response);
        }
        JsonNode role = answer(response, "GetRoleCredentials").path("roleCredentials");
        String id = role.path("accessKeyId").asText("");
        String secret = role.path("secretAccessKey").asText("");
        if (id.isEmpty() || secret.isEmpty() || !role.path("expiration").canConvertToLong()) {
            throw new S3Credentials.RefusedException("The SSO portal gave profile '" + profile + "' no role credentials");
        }
        String sessionToken = role.path("sessionToken").asText("");
        return new S3Credentials.Fetched(new S3Signer.Credentials(id, secret, sessionToken.isEmpty() ? null : sessionToken),
                Instant.ofEpochMilli(role.path("expiration").asLong()));
    }

    /**
     * The cached access token, refreshed first if it is about to expire and can be.
     */
    private String token() throws IOException {
        Path file = cacheFile();
        ObjectNode cached = read(file);
        String token = cached.path(ACCESS_TOKEN).asText("");
        Instant expires = expiresAt(cached, file);
        Instant now = clock.instant();
        if (!token.isEmpty() && now.isBefore(expires.minus(S3Credentials.REFRESH_MARGIN))) {
            return token;
        }
        boolean valid = !token.isEmpty() && now.isBefore(expires);
        Optional<String> refreshed;
        try {
            refreshed = refresh(cached, file);
        } catch (IOException e) {
            if (!valid || e instanceof InterruptedIOException) {
                throw e;
            }
            refreshed = Optional.empty(); // SSO-OIDC is down: the token still holds for now
        }
        if (refreshed.isPresent()) {
            return refreshed.get();
        }
        if (valid) {
            return token; // not refreshed, but still valid
        }
        throw new S3Credentials.RefusedException("Profile '" + profile + "''s SSO token expired at " + expires + "; " + login());
    }

    /**
     * Reads the cache file; one that cannot be parsed is read once more (the CLI writes it in place, so a login may be
     * writing it), then refused with the login to run. Jackson's message is never passed on: it can quote the file's
     * contents, a token among them.
     */
    private ObjectNode read(Path file) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                JsonNode read = JSON.readTree(Files.readAllBytes(file));
                if (read instanceof ObjectNode object) {
                    return object;
                }
            } catch (NoSuchFileException e) {
                throw new S3Credentials.RefusedException("Profile '" + profile + "' has no SSO token in " + file + "; " + login());
            } catch (JsonProcessingException e) {
                // not JSON (yet): tried once more below, and its text never reaches a message
            }
            if (attempt == 2) {
                throw new S3Credentials.RefusedException("The SSO token cache " + file + " is not a JSON object; " + login());
            }
            pause();
        }
    }

    private static void pause() throws InterruptedIOException {
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            InterruptedIOException interrupted = new InterruptedIOException("Interrupted while reading the SSO token cache");
            interrupted.initCause(e);
            throw interrupted;
        }
    }

    /**
     * An endpoint's JSON answer; one that is not JSON is a failure whose message does not quote it.
     */
    private JsonNode answer(S3Http.Response response, String call) throws IOException {
        try {
            return JSON.readTree(response.body());
        } catch (JsonProcessingException e) {
            throw new IOException(call + " for profile '" + profile + "' answered " + response.status() + " with no JSON");
        }
    }

    /**
     * Refreshes the token with SSO-OIDC, if this is a session's and the cache holds what that needs, and writes it back.
     *
     * @return the new token, or empty if it could not be refreshed
     */
    private Optional<String> refresh(ObjectNode cached, Path file) throws IOException {
        String refreshToken = cached.path(REFRESH_TOKEN).asText("");
        String clientId = cached.path("clientId").asText("");
        String clientSecret = cached.path("clientSecret").asText("");
        if (session == null || refreshToken.isEmpty() || clientId.isEmpty() || clientSecret.isEmpty()) {
            return Optional.empty();
        }
        String registrationExpires = cached.path("registrationExpiresAt").asText("");
        if (!registrationExpires.isEmpty() && !clock.instant().isBefore(parse(registrationExpires, file))) {
            return Optional.empty(); // the client's registration expired: only a new login helps
        }
        ObjectNode request = JSON.createObjectNode().put("clientId", clientId).put("clientSecret", clientSecret)
                .put("grantType", "refresh_token").put(REFRESH_TOKEN, refreshToken);
        URI uri = endpoint("AWS_ENDPOINT_URL_SSO_OIDC", "oidc.").resolve("token");
        S3Http.Response response = http.send(new S3Http.Request("POST", uri, Map.of("content-type", "application/json"),
                JSON.writeValueAsBytes(request), TIMEOUT));
        if (response.status() != 200) {
            if (response.status() >= 400 && response.status() < 500 && response.status() != 429) {
                return Optional.empty(); // refused: the refresh token is spent or revoked
            }
            throw S3Credentials.Sources.failure("SSO-OIDC's CreateToken for sso-session '" + session + "'", response);
        }
        JsonNode answer = answer(response, "CreateToken");
        String token = answer.path(ACCESS_TOKEN).asText("");
        if (token.isEmpty() || !answer.path("expiresIn").canConvertToLong()) {
            return Optional.empty();
        }
        cached.put(ACCESS_TOKEN, token);
        cached.put(EXPIRES_AT, DateTimeFormatter.ISO_INSTANT.format(
                clock.instant().plusSeconds(answer.path("expiresIn").asLong()).truncatedTo(ChronoUnit.SECONDS)));
        String newRefreshToken = answer.path(REFRESH_TOKEN).asText("");
        if (!newRefreshToken.isEmpty()) {
            cached.put(REFRESH_TOKEN, newRefreshToken);
        }
        try {
            // not after aws sso logout removed it: best effort, a logout between this check and the move is still
            // undone (the SDKs write back without any check)
            if (Files.exists(file)) {
                write(file, cached);
            }
        } catch (IOException e) {
            // the new token is valid all the same; the CLI's next refresh or login writes the cache. Nothing is
            // logged: the module has no logger, and the message could only name the file
        }
        return Optional.of(token);
    }

    /**
     * Writes the cache file whole, through a temporary file of this writer's own moved over it, so a reader never sees
     * half of it and two writers never mix theirs. The temporary file is created readable by its owner only (on
     * POSIX), as the CLI creates the cache, since it holds the refresh token and the client's secret.
     */
    private static void write(Path file, ObjectNode cached) throws IOException {
        Path temporary;
        try {
            temporary = Files.createTempFile(file.getParent(), file.getFileName() + ".", ".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException e) {
            temporary = Files.createTempFile(file.getParent(), file.getFileName() + ".", ".tmp"); // not POSIX: the user's own folder
        }
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                channel.write(ByteBuffer.wrap(JSON.writeValueAsBytes(cached)));
                channel.force(true); // on disk before it replaces the cache: a rotated refresh token is not lost in a crash
            }
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private Instant expiresAt(JsonNode cached, Path file) throws S3Credentials.RefusedException {
        String value = cached.path(EXPIRES_AT).asText("");
        if (value.isEmpty()) {
            throw new S3Credentials.RefusedException("The SSO token cache " + file + " has no expiresAt; " + login());
        }
        return parse(value, file);
    }

    /**
     * A time in the cache: ISO 8601 in UTC, as {@code 2026-11-29T12:00:00Z}; older CLIs wrote {@code UTC} for the zone.
     */
    private Instant parse(String value, Path file) throws S3Credentials.RefusedException {
        String iso = value.endsWith("UTC") ? value.substring(0, value.length() - 3).strip() + "Z" : value;
        try {
            return DateTimeFormatter.ISO_OFFSET_DATE_TIME.parse(iso, Instant::from);
        } catch (DateTimeParseException e) {
            throw new S3Credentials.RefusedException("The SSO token cache " + file + " has a time that is not ISO 8601: "
                    + value + "; " + login(), e);
        }
    }

    /**
     * The token's cache file: the SHA-1 of the session's name, or of the start URL in the older form, as the CLI names
     * it.
     */
    Path cacheFile() {
        return environment.home().resolve(".aws").resolve("sso").resolve("cache")
                .resolve(sha1Hex(session != null ? session : startUrl) + ".json");
    }

    @SuppressWarnings("java:S4790") // SHA-1 names the CLI's cache file; it protects nothing
    static String sha1Hex(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("The JDK has no SHA-1", e);
        }
    }

    private URI endpoint(String variable, String host) {
        String configured = environment.variable(variable).orElse(null);
        String base = configured != null ? configured : "https://" + host + ssoRegion + "." + S3Endpoints.domain(ssoRegion);
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return URI.create(base + "/");
    }

    private String login() {
        return session != null ? "run aws sso login --sso-session " + session : "run aws sso login --profile " + profile;
    }

    @Override
    public String toString() {
        return "SSO profile " + profile + " (role " + roleName + " in account " + accountId + ")";
    }
}

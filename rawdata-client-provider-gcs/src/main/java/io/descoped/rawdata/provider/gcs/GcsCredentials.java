package io.descoped.rawdata.provider.gcs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;

/**
 * What authorizes the requests to GCS: an OAuth 2.0 access token from Google, or nothing for an emulator.
 * <p>
 * The sources are Google's own: a service account key (a JWT signed with the key and exchanged for a token), a
 * gcloud user (a refresh token, also after a sign-in through the organisation's SSO), a workforce identity
 * federation user ({@code external_account_authorized_user}: a refresh token exchanged at Google's STS), a service
 * account impersonated by one of these ({@code impersonated_service_account}: IAM Credentials'
 * {@code generateAccessToken}), and the metadata server of a Google Cloud runtime (GCE, GKE, Cloud Run, Cloud
 * Functions). {@link #applicationDefault} finds them in the order of Google's Application Default Credentials.
 * Tokens are kept until five minutes before they expire. A credential's {@code toString} never shows a secret.
 */
abstract class GcsCredentials {

    /**
     * The scope of the tokens: reading and writing objects.
     */
    static final String SCOPE = "https://www.googleapis.com/auth/devstorage.read_write";
    /**
     * The scope a service account that impersonates another asks for: IAM Credentials' generateAccessToken needs it
     * (or the iam scope), as Google's libraries ask for it.
     */
    static final String CLOUD_PLATFORM = "https://www.googleapis.com/auth/cloud-platform";
    /** The only universe this provider's endpoints are in. */
    static final String UNIVERSE = "googleapis.com";
    /** The most of an endpoint's error answer a message carries. */
    private static final int MAX_DETAIL = 300;
    static final String GOOGLE_TOKEN_URI = "https://oauth2.googleapis.com/token";
    /** Google's STS, where a workforce identity federation user's refresh token is exchanged. */
    static final String GOOGLE_STS_URI = "https://sts.googleapis.com/v1/oauthtoken";
    private static final String IMPERSONATED = "impersonated_service_account";
    private static final String CLIENT_ID = "client_id";
    private static final String CLIENT_SECRET = "client_secret";
    private static final String GRANT_TYPE = "grant_type";
    static final String METADATA_HOST = "metadata.google.internal";

    private static final String REFRESH_TOKEN = "refresh_token";
    private static final String GCLOUD_FILE = "application_default_credentials.json";
    private static final String METADATA_FLAVOR = "Metadata-Flavor";
    private static final String GOOGLE = "Google";

    private static final Duration REFRESH_MARGIN = Duration.ofMinutes(5);
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    /** The scheme of an access token in an {@code Authorization} header. */
    static final String BEARER = "Bearer ";
    private static final String TOKEN_FAILED = "Getting an access token for ";
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * No credentials: requests go without authorization, as an emulator accepts.
     */
    static final GcsCredentials NONE = new GcsCredentials() {
        @Override
        Optional<String> authorization() {
            return Optional.empty();
        }

        @Override
        boolean authorizes() {
            return false;
        }

        @Override
        public String toString() {
            return "none";
        }
    };

    /**
     * The value of the {@code Authorization} header, fetching or refreshing the token if needed.
     *
     * @return {@code Bearer <token>}, or empty for no authorization
     * @throws IOException if no token can be had
     */
    abstract Optional<String> authorization() throws IOException;

    /**
     * Whether requests carry a token, so that a 401 is worth a new one.
     *
     * @return true unless these are no credentials
     */
    boolean authorizes() {
        return true;
    }

    /**
     * Forgets the kept token if it is the one GCS refused (401, for example revoked, or the clock is off), so that the
     * next {@link #authorization()} fetches a new one. A token fetched since, by another request that was refused
     * too, is kept: requests refused together fetch one new token, not one each.
     *
     * @param rejected the {@code Authorization} value the refused request carried, or null if none
     */
    void invalidate(String rejected) {
        // nothing is kept by default
    }

    /**
     * Getting a token failed: the token endpoint or the metadata server, not the bucket. Retried like the request,
     * and never reported as throttling of uploads. Anything the fetch throws becomes one, a {@code RuntimeException}
     * too, so the requests waiting for the fetch and the one that fetched get the same failure; a bug in building the
     * token request therefore shows only once the retries are spent ({@code retry.max-seconds}).
     */
    static class TokenException extends IOException {

        private static final long serialVersionUID = 1L;

        TokenException(String message) {
            super(message);
        }

        TokenException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Google refused to give a token (a 4xx from the token endpoint, such as {@code invalid_grant}): retrying does
     * not help.
     */
    static final class RefusedException extends TokenException {

        private static final long serialVersionUID = 1L;

        private final int status;

        RefusedException(String message) {
            this(message, -1);
        }

        RefusedException(String message, int status) {
            super(message);
            this.status = status;
        }

        /**
         * The HTTP status the endpoint refused with.
         *
         * @return the status, or -1 if the refusal was not an endpoint's answer
         */
        int status() {
            return status;
        }
    }

    /**
     * Reads a credentials file: a service account key, or one gcloud writes: a user's application default credentials,
     * a workforce identity federation user's, or an impersonated service account's.
     *
     * @param file the JSON file
     * @param http the client for the token endpoint
     * @return the credentials
     * @throws IOException              if the file cannot be read
     * @throws IllegalArgumentException if it is not such a file, or of a type this provider does not support
     */
    static GcsCredentials fromFile(Path file, HttpClient http) throws IOException {
        return fromFile(file, http, Clock.systemUTC());
    }

    /**
     * Reads a credentials file, with the clock that times its tokens.
     */
    static GcsCredentials fromFile(Path file, HttpClient http, Clock clock) throws IOException {
        JsonNode json = JSON.readTree(Files.readAllBytes(file));
        universe(json, file);
        if (IMPERSONATED.equals(json.path("type").asText(""))) {
            JsonNode source = json.path("source_credentials");
            if (!source.isObject() || IMPERSONATED.equals(source.path("type").asText(""))) {
                throw new IllegalArgumentException("Credentials file " + file + " impersonates a service account without"
                        + " source_credentials of another type");
            }
            List<String> delegates = new ArrayList<>();
            json.path("delegates").forEach(delegate -> delegates.add(delegate.asText()));
            universe(source, file);
            return new Impersonated(fromJson(source, file, http, clock, CLOUD_PLATFORM),
                    secureUri(text(json, "service_account_impersonation_url", file), "service_account_impersonation_url", file),
                    delegates, http, clock);
        }
        return fromJson(json, file, http, clock, SCOPE);
    }

    /**
     * Refuses a file of another universe than Google's public one: its tokens are not for this provider's endpoints.
     */
    private static void universe(JsonNode json, Path file) {
        String universe = json.path("universe_domain").asText(UNIVERSE);
        if (!UNIVERSE.equals(universe)) {
            throw new IllegalArgumentException("Credentials file " + file + " is for the universe '" + universe
                    + "'; the gcs provider supports " + UNIVERSE + " only");
        }
    }

    /**
     * Credentials from a file's JSON; a service account asks for the given scope.
     */
    private static GcsCredentials fromJson(JsonNode json, Path file, HttpClient http, Clock clock, String scope) {
        String type = json.path("type").asText("");
        switch (type) {
            case "service_account":
                return new ServiceAccount(text(json, "client_email", file), privateKey(text(json, "private_key", file), file),
                        json.path("private_key_id").asText(null), tokenUri(json, file), scope, http, clock);
            case "authorized_user":
                return new AuthorizedUser(text(json, CLIENT_ID, file), text(json, CLIENT_SECRET, file),
                        text(json, REFRESH_TOKEN, file), tokenUri(json, file), http, clock);
            case "external_account_authorized_user":
                return new WorkforceUser(text(json, CLIENT_ID, file), text(json, CLIENT_SECRET, file),
                        text(json, REFRESH_TOKEN, file),
                        secureUri(json.path("token_url").asText(GOOGLE_STS_URI), "token_url", file), http, clock);
            default:
                throw new IllegalArgumentException("Credentials file " + file + " has type '" + type + "'; the gcs provider"
                        + " supports service_account, authorized_user, external_account_authorized_user and"
                        + " impersonated_service_account files, and the metadata server");
        }
    }

    /**
     * The file's {@code token_uri}, Google's by default. A token request carries a signed assertion or a client secret
     * and a refresh token, so it goes only over https, or to this machine's loopback address (a test's local server).
     */
    static String tokenUri(JsonNode json, Path file) {
        return secureUri(json.path("token_uri").asText(GOOGLE_TOKEN_URI), "token_uri", file);
    }

    /**
     * A URI of a credentials file that secrets or tokens are sent to: https, or this machine's loopback address.
     */
    static String secureUri(String uri, String field, Path file) {
        URI parsed;
        try {
            parsed = URI.create(uri);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Credentials file " + file + " has a " + field + " that is not a URI: " + uri, e);
        }
        boolean loopback = "http".equalsIgnoreCase(parsed.getScheme()) && parsed.getHost() != null
                && (parsed.getHost().equals("localhost") || parsed.getHost().equals("127.0.0.1") || parsed.getHost().equals("[::1]"));
        if (!"https".equalsIgnoreCase(parsed.getScheme()) && !loopback || parsed.getHost() == null) {
            throw new IllegalArgumentException("Credentials file " + file + " has a " + field + " that is not https: " + uri
                    + "; its secrets would be sent in clear text");
        }
        return uri;
    }

    /**
     * The metadata server of a Google Cloud runtime (GCE, GKE, Cloud Run): tokens for the runtime's service account.
     * It is not asked until the first request.
     *
     * @param environment the environment variables; {@code GCE_METADATA_HOST} overrides the server's address
     * @param http        the client for the metadata server
     * @return the credentials
     */
    static GcsCredentials computeEngine(Map<String, String> environment, HttpClient http) {
        String host = environment.getOrDefault("GCE_METADATA_HOST", METADATA_HOST);
        return new MetadataServer("http://" + host, http, Clock.systemUTC());
    }

    /**
     * Finds Application Default Credentials: the key file in {@code GOOGLE_APPLICATION_CREDENTIALS}, gcloud's file,
     * then the metadata server if it answers.
     *
     * @param environment the environment variables
     * @param home        the user's home folder
     * @param http        the client for the token endpoints
     * @return the credentials
     * @throws IOException if none are found, or a file cannot be read
     */
    static GcsCredentials applicationDefault(Map<String, String> environment, Path home, HttpClient http) throws IOException {
        String named = environment.get("GOOGLE_APPLICATION_CREDENTIALS");
        if (named != null && !named.isBlank()) {
            return fromFile(Path.of(named), http);
        }
        Path gcloud = gcloudFile(environment, home);
        if (Files.isRegularFile(gcloud)) {
            return fromFile(gcloud, http);
        }
        String host = environment.getOrDefault("GCE_METADATA_HOST", METADATA_HOST);
        MetadataServer metadata = new MetadataServer("http://" + host, http, Clock.systemUTC());
        if (metadata.answers()) {
            return metadata;
        }
        throw new IOException("No Application Default Credentials: set GOOGLE_APPLICATION_CREDENTIALS to a key file, run "
                + "'gcloud auth application-default login', or run on Google Cloud (no metadata server at " + host + ")");
    }

    private static Path gcloudFile(Map<String, String> environment, Path home) {
        String config = environment.get("CLOUDSDK_CONFIG");
        if (config != null && !config.isBlank()) {
            return Path.of(config, GCLOUD_FILE);
        }
        String appData = environment.get("APPDATA");
        if (appData != null && System.getProperty("os.name", "").startsWith("Windows")) {
            return Path.of(appData, "gcloud", GCLOUD_FILE);
        }
        return home.resolve(".config").resolve("gcloud").resolve(GCLOUD_FILE);
    }

    private static String text(JsonNode json, String field, Path file) {
        String value = json.path(field).asText("");
        if (value.isEmpty()) {
            throw new IllegalArgumentException("Credentials file " + file + " has no " + field);
        }
        return value;
    }

    static PrivateKey privateKey(String pem, Path file) {
        String base64 = pem.replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "").replaceAll("\\s", "");
        try {
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(base64)));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalArgumentException("Credentials file " + file + " has no RSA private key in PKCS#8 PEM", e);
        }
    }

    /**
     * Credentials that fetch an access token and keep it until shortly before it expires. One fetch runs at a time,
     * and every request that needs a token meanwhile takes its outcome: the token, or the failure, which is kept for
     * {@link #FAILURE_KEPT} so that requests failing at once do not each ask the token endpoint again, one after
     * another, while it is down or hangs.
     */
    abstract static class Token extends GcsCredentials {

        /** How long a failed fetch is the answer for every request, before one fetches again. */
        static final Duration FAILURE_KEPT = Duration.ofSeconds(1);
        /** A held token is not used when it expires within this, as Google's libraries' expiration margin. */
        static final Duration EXPIRY_MARGIN = Duration.ofMinutes(3);

        private final HttpClient http;
        private final Clock clock;
        private String accessToken; // guarded by this
        private Instant refreshAt = Instant.MIN; // guarded by this
        private Instant expiresAt = Instant.MIN; // guarded by this: when the held token expires
        private CompletableFuture<String> fetching; // guarded by this: the fetch in flight
        private IOException failed; // guarded by this: the last fetch's failure
        private Instant failedUntil = Instant.MIN; // guarded by this

        Token(HttpClient http, Clock clock) {
            this.http = http;
            this.clock = clock;
        }

        /**
         * Builds the request for a new token; {@link #issue()} reads its answer (by default Google's OAuth JSON).
         */
        abstract HttpRequest tokenRequest() throws IOException;

        /**
         * A token and how long it lives.
         *
         * @param token     the access token
         * @param expiresIn its lifetime from when it was asked for
         */
        record Issued(String token, Duration expiresIn) {
        }

        /**
         * Asks for a new token: by default {@link #tokenRequest()}, answered with Google's OAuth JSON.
         */
        Issued issue() throws IOException {
            return oauth(call(tokenRequest()));
        }

        /**
         * A token from Google's OAuth JSON: {@code access_token} and {@code expires_in}.
         */
        final Issued oauth(JsonNode response) throws TokenException {
            String fetched = response.path("access_token").asText("");
            if (fetched.isEmpty()) {
                throw new TokenException("The token response of " + this + " has no access_token");
            }
            long expiresIn = response.path("expires_in").asLong(0);
            if (expiresIn <= 0) { // as Google's libraries: without it the token would be fetched on every request
                throw new TokenException("The token response of " + this + " has no positive expires_in");
            }
            return new Issued(fetched, Duration.ofSeconds(expiresIn));
        }

        @Override
        final Optional<String> authorization() throws IOException {
            while (true) {
                CompletableFuture<String> outcome;
                boolean fetcher = false;
                synchronized (this) {
                    Instant now = clock.instant();
                    if (accessToken != null && now.isBefore(refreshAt)) {
                        return Optional.of(BEARER + accessToken);
                    }
                    if (failed != null && now.isBefore(failedUntil)) {
                        throw copy(failed);
                    }
                    if (fetching == null) {
                        fetching = new CompletableFuture<>();
                        fetcher = true;
                    }
                    outcome = fetching;
                }
                String token = fetcher ? fetch(outcome) : await(outcome);
                if (token != null) {
                    return Optional.of(BEARER + token);
                }
                // the fetcher was interrupted: its interrupt is its own, so this request fetches again
            }
        }

        /**
         * The outcome a fetcher that was interrupted hands its waiters: no token and no failure of theirs.
         */
        private static final class FetcherInterrupted extends IOException {
            private static final long serialVersionUID = 1L;

            FetcherInterrupted() {
                super("the fetching thread was interrupted");
            }
        }

        /**
         * Fetches a token, outside the lock, and hands its outcome to every request waiting for it.
         */
        private String fetch(CompletableFuture<String> outcome) throws IOException {
            try {
                Instant asked = clock.instant();
                Issued issued = issue();
                String fetched = issued.token();
                Instant refresh = asked.plus(lifetime(issued.expiresIn()));
                synchronized (this) {
                    accessToken = fetched;
                    refreshAt = refresh;
                    expiresAt = asked.plus(issued.expiresIn());
                    failed = null;
                    fetching = null;
                }
                outcome.complete(fetched);
                return fetched;
            } catch (IOException | RuntimeException e) {
                if (Thread.currentThread().isInterrupted()) { // this thread's interrupt, not the endpoint's failure
                    end(outcome, new FetcherInterrupted(), false);
                    throw e instanceof InterruptedIOException interrupted ? interrupted : interrupted(e);
                }
                TokenException failure = e instanceof TokenException token ? token
                        : new TokenException(TOKEN_FAILED + this + " failed: " + e, e);
                String held = held();
                if (held != null) { // the held token is still good: used, and the fetch tried again shortly
                    outcome.complete(held);
                    return held;
                }
                end(outcome, failure, true);
                throw failure; // the same failure the waiting requests get
            } finally {
                if (!outcome.isDone()) { // an Error: the waiting requests must not wait for ever
                    end(outcome, new TokenException(TOKEN_FAILED + this + " failed"), false);
                }
            }
        }

        /**
         * Ends a fetch that failed: no fetch is in flight any more, the waiting requests get the failure, and it is
         * kept for {@link #FAILURE_KEPT} if it is the endpoint's.
         */
        private void end(CompletableFuture<String> outcome, IOException failure, boolean keep) {
            synchronized (this) {
                fetching = null;
                if (keep) {
                    failed = failure;
                    failedUntil = clock.instant().plus(FAILURE_KEPT);
                }
            }
            outcome.completeExceptionally(failure);
        }

        private static InterruptedIOException interrupted(Exception cause) {
            InterruptedIOException interrupted = new InterruptedIOException("Interrupted while getting an access token");
            interrupted.initCause(cause);
            return interrupted;
        }

        private String await(CompletableFuture<String> outcome) throws IOException {
            try {
                return outcome.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                InterruptedIOException interrupted = new InterruptedIOException("Interrupted while waiting for an access token");
                interrupted.initCause(e);
                throw interrupted;
            } catch (ExecutionException e) {
                if (e.getCause() instanceof FetcherInterrupted) {
                    return null;
                }
                throw copy((IOException) e.getCause());
            }
        }

        /**
         * A shared failure for this request's thread, of the same kind (a refusal stays a refusal, not retried).
         */
        private static IOException copy(IOException failure) {
            IOException copy = failure instanceof RefusedException ? new RefusedException(failure.getMessage())
                    : new TokenException(failure.getMessage());
            copy.initCause(failure);
            return copy;
        }

        /**
         * After a fetch failed: the held token if it is still good for longer than {@link #EXPIRY_MARGIN}, as Google's
         * libraries use a stale token while it can be, with the next fetch {@link #FAILURE_KEPT} away; otherwise null.
         */
        private synchronized String held() {
            Instant now = clock.instant();
            fetching = null;
            if (accessToken == null || !now.isBefore(expiresAt.minus(EXPIRY_MARGIN))) {
                return null;
            }
            refreshAt = now.plus(FAILURE_KEPT);
            return accessToken;
        }

        /**
         * How long a token with this lifetime is used: until five minutes before it expires, or until half its
         * lifetime is over if that comes first, so a token with little time left is not fetched on every call.
         */
        static Duration lifetime(Duration expiresIn) {
            Duration half = expiresIn.dividedBy(2);
            Duration beforeExpiry = expiresIn.minus(REFRESH_MARGIN);
            return beforeExpiry.compareTo(half) > 0 ? beforeExpiry : half;
        }

        @Override
        final synchronized void invalidate(String rejected) {
            if (accessToken != null && (BEARER + accessToken).equals(rejected)) {
                accessToken = null;
            }
        }

        final Clock clock() {
            return clock;
        }

        final HttpClient http() {
            return http;
        }

        JsonNode call(HttpRequest request) throws IOException {
            try {
                HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
                int status = response.statusCode();
                if (status != 200) {
                    // the body of an OAuth error names the problem (invalid_grant, …) and holds no secret
                    String body = new String(response.body(), StandardCharsets.UTF_8);
                    String message = TOKEN_FAILED + this + " failed: HTTP " + status + " "
                            + (body.length() > MAX_DETAIL ? body.substring(0, MAX_DETAIL) + "…" : body);
                    throw GcsClient.retryable(status) ? new TokenException(message) : new RefusedException(message, status);
                }
                return JSON.readTree(response.body());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                InterruptedIOException interrupted = new InterruptedIOException("Interrupted while getting an access token");
                interrupted.initCause(e);
                throw interrupted;
            }
        }

        static HttpRequest form(String uri, Map<String, String> fields) {
            String body = fields.entrySet().stream()
                    .map(field -> URLEncoder.encode(field.getKey(), StandardCharsets.UTF_8) + "=" + URLEncoder.encode(field.getValue(), StandardCharsets.UTF_8))
                    .collect(Collectors.joining("&"));
            return HttpRequest.newBuilder(URI.create(uri)).timeout(TIMEOUT)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        }
    }

    /**
     * A service account key: a JWT signed with the key (RS256) is exchanged for an access token at the token URI.
     */
    static final class ServiceAccount extends Token {

        private final String email;
        private final PrivateKey key;
        private final String keyId;
        private final String tokenUri;
        private final String scope;

        ServiceAccount(String email, PrivateKey key, String keyId, String tokenUri, HttpClient http, Clock clock) {
            this(email, key, keyId, tokenUri, SCOPE, http, clock);
        }

        ServiceAccount(String email, PrivateKey key, String keyId, String tokenUri, String scope, HttpClient http, Clock clock) {
            super(http, clock);
            this.email = email;
            this.key = key;
            this.keyId = keyId;
            this.tokenUri = tokenUri;
            this.scope = scope;
        }

        @Override
        HttpRequest tokenRequest() throws IOException {
            long now = clock().instant().getEpochSecond();
            Map<String, Object> header = new LinkedHashMap<>();
            header.put("alg", "RS256");
            header.put("typ", "JWT");
            if (keyId != null) {
                header.put("kid", keyId);
            }
            Map<String, Object> claims = new LinkedHashMap<>();
            claims.put("iss", email);
            claims.put("scope", scope);
            claims.put("aud", tokenUri);
            claims.put("iat", now);
            claims.put("exp", now + 3600);
            String unsigned = base64Url(JSON.writeValueAsBytes(header)) + "." + base64Url(JSON.writeValueAsBytes(claims));
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put(GRANT_TYPE, "urn:ietf:params:oauth:grant-type:jwt-bearer");
            fields.put("assertion", unsigned + "." + base64Url(sign(unsigned)));
            return form(tokenUri, fields);
        }

        private byte[] sign(String content) throws IOException {
            try {
                Signature signature = Signature.getInstance("SHA256withRSA");
                signature.initSign(key);
                signature.update(content.getBytes(StandardCharsets.US_ASCII));
                return signature.sign();
            } catch (GeneralSecurityException e) {
                throw new IOException("Cannot sign the token request of " + this, e);
            }
        }

        private static String base64Url(byte[] bytes) {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        }

        @Override
        public String toString() {
            return "service account " + email;
        }
    }

    /**
     * A gcloud user's application default credentials: a refresh token is exchanged for an access token.
     */
    static final class AuthorizedUser extends Token {

        private final String clientId;
        private final String clientSecret;
        private final String refreshToken;
        private final String tokenUri;

        AuthorizedUser(String clientId, String clientSecret, String refreshToken, String tokenUri, HttpClient http, Clock clock) {
            super(http, clock);
            this.clientId = clientId;
            this.clientSecret = clientSecret;
            this.refreshToken = refreshToken;
            this.tokenUri = tokenUri;
        }

        @Override
        HttpRequest tokenRequest() {
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put(GRANT_TYPE, REFRESH_TOKEN);
            fields.put(CLIENT_ID, clientId);
            fields.put(CLIENT_SECRET, clientSecret);
            fields.put(REFRESH_TOKEN, refreshToken);
            return form(tokenUri, fields);
        }

        @Override
        public String toString() {
            return "gcloud user credentials";
        }
    }

    /**
     * A workforce identity federation user ({@code gcloud auth application-default login --login-config=...}): someone
     * who signed in through the organisation's identity provider (SSO) without a Google account. The refresh token is
     * exchanged at Google's STS, the client authenticated with HTTP Basic if the file names one; the federated token
     * it gives is accepted by GCS. A new refresh token in the answer replaces the old one, in memory.
     */
    static final class WorkforceUser extends Token {

        private final String clientId;
        private final String clientSecret;
        private final String tokenUrl;
        private String refreshToken; // guarded by this

        WorkforceUser(String clientId, String clientSecret, String refreshToken, String tokenUrl, HttpClient http, Clock clock) {
            super(http, clock);
            this.clientId = clientId;
            this.clientSecret = clientSecret;
            this.refreshToken = refreshToken;
            this.tokenUrl = tokenUrl;
        }

        @Override
        HttpRequest tokenRequest() {
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put(GRANT_TYPE, REFRESH_TOKEN);
            synchronized (this) {
                fields.put(REFRESH_TOKEN, refreshToken);
            }
            HttpRequest form = form(tokenUrl, fields);
            if (clientId.isEmpty() || clientSecret.isEmpty()) {
                return form; // HTTP Basic only with both, as Google's libraries send it
            }
            String basic = Base64.getEncoder().encodeToString((clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
            return HttpRequest.newBuilder(form, (name, value) -> true).header("Authorization", "Basic " + basic).build();
        }

        @Override
        Issued issue() throws IOException {
            JsonNode response = call(tokenRequest());
            Issued issued = oauth(response);
            String rotated = response.path(REFRESH_TOKEN).asText("");
            if (!rotated.isEmpty()) {
                synchronized (this) {
                    refreshToken = rotated;
                }
            }
            return issued;
        }

        @Override
        public String toString() {
            return "workforce identity federation user credentials";
        }
    }

    /**
     * A service account impersonated with another credential's token ({@code gcloud auth application-default login
     * --impersonate-service-account=...}): IAM Credentials' {@code generateAccessToken}, for the storage scope only,
     * through the delegates the file names.
     */
    static final class Impersonated extends Token {

        private static final Duration LIFETIME = Duration.ofHours(1);

        private final GcsCredentials source;
        private final String url;
        private final List<String> delegates;

        Impersonated(GcsCredentials source, String url, List<String> delegates, HttpClient http, Clock clock) {
            super(http, clock);
            this.source = source;
            this.url = url;
            this.delegates = List.copyOf(delegates);
        }

        @Override
        HttpRequest tokenRequest() throws IOException {
            return request(source.authorization().orElseThrow(() -> new RefusedException(
                    "Impersonating a service account needs source credentials that give a token")));
        }

        private HttpRequest request(String authorization) throws IOException {
            ObjectNode body = JSON.createObjectNode();
            body.putArray("scope").add(SCOPE);
            ArrayNode chain = body.putArray("delegates");
            delegates.forEach(chain::add);
            body.put("lifetime", LIFETIME.toSeconds() + "s");
            return HttpRequest.newBuilder(URI.create(url)).timeout(TIMEOUT)
                    .header("Content-Type", "application/json").header("Authorization", authorization)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body))).build();
        }

        @Override
        Issued issue() throws IOException {
            Instant asked = clock().instant();
            String authorization = source.authorization().orElseThrow(() -> new RefusedException(
                    "Impersonating a service account needs source credentials that give a token"));
            JsonNode response;
            try {
                response = call(request(authorization));
            } catch (RefusedException e) {
                if (e.status() != 401) {
                    throw e;
                }
                // IAM refused the source's token (revoked, or the clock is off): once more with a new one
                source.invalidate(authorization);
                response = call(request(source.authorization().orElseThrow(() -> e)));
            }
            String fetched = response.path("accessToken").asText("");
            String expires = response.path("expireTime").asText("");
            if (fetched.isEmpty() || expires.isEmpty()) {
                throw new TokenException("The generateAccessToken response of " + this + " has no accessToken or expireTime");
            }
            try {
                Duration lifetime = Duration.between(asked, Instant.parse(expires));
                if (lifetime.isNegative() || lifetime.isZero()) {
                    throw new TokenException("The token of " + this + " had expired when it was issued (" + expires + ")");
                }
                return new Issued(fetched, lifetime);
            } catch (DateTimeParseException e) {
                throw new TokenException("The generateAccessToken response of " + this + " has an expireTime that is"
                        + " not RFC 3339: " + expires, e);
            }
        }

        @Override
        public String toString() {
            String account = url.contains("/serviceAccounts/") ? url.substring(url.indexOf("/serviceAccounts/") + 17) : url;
            int colon = account.indexOf(':');
            return "service account " + (colon < 0 ? account : account.substring(0, colon)) + " impersonated by " + source;
        }
    }

    /**
     * The metadata server of a Google Cloud runtime, which gives tokens for the runtime's service account.
     */
    static final class MetadataServer extends Token {

        private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(2);

        private final String root;

        MetadataServer(String root, HttpClient http, Clock clock) {
            super(http, clock);
            this.root = root;
        }

        @Override
        HttpRequest tokenRequest() {
            return HttpRequest.newBuilder(URI.create(root + "/computeMetadata/v1/instance/service-accounts/default/token"))
                    .timeout(TIMEOUT).header(METADATA_FLAVOR, GOOGLE).GET().build();
        }

        /**
         * Whether a metadata server answers here.
         */
        boolean answers() throws InterruptedIOException {
            HttpRequest probe = HttpRequest.newBuilder(URI.create(root + "/computeMetadata/v1/")).timeout(PROBE_TIMEOUT)
                    .header(METADATA_FLAVOR, GOOGLE).GET().build();
            try {
                HttpResponse<Void> response = http().send(probe, HttpResponse.BodyHandlers.discarding());
                return GOOGLE.equals(response.headers().firstValue(METADATA_FLAVOR).orElse(null));
            } catch (IOException e) {
                return false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                InterruptedIOException interrupted = new InterruptedIOException("Interrupted while looking for a metadata server");
                interrupted.initCause(e);
                throw interrupted;
            }
        }

        @Override
        public String toString() {
            return "metadata server " + root;
        }
    }
}

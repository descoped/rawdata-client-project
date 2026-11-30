package io.descoped.rawdata.provider.s3;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

/**
 * What signs the requests to S3: credentials from the sources the AWS SDKs use, found in their order, with no SDK.
 * <p>
 * {@code s3.credentials} chooses: {@code static} (the configuration's keys), {@code anonymous} (requests are not
 * signed), {@code profile} (the profile {@code s3.profile} of the shared files) or {@code default}, the chain:
 * <ol>
 *     <li>the system properties {@code aws.accessKeyId}, {@code aws.secretAccessKey} ({@code aws.secretKey}) and
 *     {@code aws.sessionToken};</li>
 *     <li>the environment: {@code AWS_ACCESS_KEY_ID}, {@code AWS_SECRET_ACCESS_KEY}, {@code AWS_SESSION_TOKEN};</li>
 *     <li>web identity (EKS IRSA, OIDC): {@code AWS_WEB_IDENTITY_TOKEN_FILE} and {@code AWS_ROLE_ARN}, exchanged with
 *     STS {@code AssumeRoleWithWebIdentity};</li>
 *     <li>the profile ({@code aws.profile}, {@code AWS_PROFILE}, else {@code default}) of the shared files, if it has
 *     credentials: keys, a role to assume ({@code role_arn} with {@code source_profile} or
 *     {@code credential_source}), a web identity token file, or a {@code credential_process};</li>
 *     <li>the container's endpoint (ECS, EKS Pod Identity): {@code AWS_CONTAINER_CREDENTIALS_RELATIVE_URI} or
 *     {@code AWS_CONTAINER_CREDENTIALS_FULL_URI}, with {@code AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE} or
 *     {@code AWS_CONTAINER_AUTHORIZATION_TOKEN};</li>
 *     <li>the EC2 instance metadata service, IMDSv2, unless {@code AWS_EC2_METADATA_DISABLED} is {@code true}.</li>
 * </ol>
 * The chain looks at its first request, takes the first source that applies, and keeps it. A profile that signs in
 * with IAM Identity Center (SSO) uses the token {@code aws sso login} cached, see {@link AwsSso}.
 * <p>
 * Temporary credentials are kept until five minutes before they expire (or half their life, if that is shorter), and
 * fetched again by one request at a time, outside any lock; the requests waiting meanwhile get the same outcome. If
 * fetching fails while the kept ones are still valid, they are used; otherwise the failure is every request's answer
 * for a second, so a source that is down or hangs is not asked once per request.
 * Nothing here logs or shows a secret.
 */
abstract class S3Credentials implements AutoCloseable {

    /** How long before they expire temporary credentials are fetched again. */
    static final Duration REFRESH_MARGIN = Duration.ofMinutes(5);
    /** Kept credentials are not used in their last minute, when a fetch fails, as the AWS SDKs stop then. */
    static final Duration STALE = Duration.ofMinutes(1);
    /** The most of an error answer's text a message carries. */
    private static final int MAX_DETAIL = 300;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration METADATA_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration ENDPOINT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration PROCESS_TIMEOUT = Duration.ofMinutes(1);
    private static final int PROCESS_MAX_OUTPUT = 64 << 10;
    private static final String STATIC_KIND = "static";
    private static final String ANONYMOUS_KIND = "anonymous";
    private static final String PROFILE_KIND = "profile";
    private static final String ACTION = "Action";
    private static final String VERSION = "Version";
    private static final String ROLE_ARN = "RoleArn";
    private static final String STS_VERSION = "2011-06-15";
    private static final String CREDENTIAL_PROCESS = "credential_process";
    // AWS's fixed link-local addresses of the instance metadata and the container credentials endpoints
    @SuppressWarnings("java:S1313")
    private static final String IMDS = "http://169.254.169.254";
    @SuppressWarnings("java:S1313")
    private static final String ECS = "http://169.254.170.2";
    @SuppressWarnings("java:S1313")
    private static final Set<String> CONTAINER_HOSTS = Set.of("169.254.170.2", "169.254.170.23", "fd00:ec2::23", "[fd00:ec2::23]");

    /**
     * No credentials: requests are not signed, as a public bucket or an emulator takes them.
     */
    static final S3Credentials ANONYMOUS = new S3Credentials() {
        @Override
        Optional<S3Signer.Credentials> get() {
            return Optional.empty();
        }

        @Override
        public String toString() {
            return ANONYMOUS_KIND;
        }
    };

    /**
     * The credentials for the next request.
     *
     * @return the credentials, or empty to send requests unsigned
     * @throws RefusedException if the source refused, or is set up wrong: trying again does not help
     * @throws IOException      if the source could not be reached
     */
    abstract Optional<S3Signer.Credentials> get() throws IOException;

    /**
     * S3 said these credentials expired: the next {@link #get()} fetches new ones. Credentials fetched since, by
     * another refused request, are kept.
     *
     * @param refused the credentials the refused request was signed with
     */
    void expire(S3Signer.Credentials refused) {
        // nothing is kept by default
    }

    /**
     * Frees what the source holds.
     */
    @Override
    public void close() {
        // nothing is held by default
    }

    /**
     * A source refused to give credentials, or is set up wrong (a profile that does not exist, a malformed
     * answer): retrying does not help.
     */
    static final class RefusedException extends IOException {
        private static final long serialVersionUID = 1L;

        RefusedException(String message) {
            super(message);
        }

        RefusedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Credentials as the configuration chooses them ({@code s3.credentials}).
     *
     * @param kind        {@code default}, {@code profile}, {@code static} or {@code anonymous}
     * @param settings    the configuration's other values, by key ({@code s3.profile}, {@code s3.access-key-id},
     *                    {@code s3.secret-access-key}), absent keys null
     * @param environment where the AWS settings come from
     * @param region      the region of STS, for web identity and roles
     * @param http        how the credentials' endpoints are asked; closed by the caller
     * @param clock       the clock that times temporary credentials
     * @return the credentials
     * @throws IllegalArgumentException if the kind is unknown or a value it needs is missing
     */
    static S3Credentials of(String kind, UnaryOperator<String> settings, AwsEnvironment environment, String region,
                            S3Http http, Clock clock) {
        checkKind(kind);
        Sources sources = new Sources(environment, region, http, clock);
        switch (kind) {
            case STATIC_KIND:
                return fixed(new S3Signer.Credentials(required(settings, S3RawdataClientInitializer.ACCESS_KEY_ID),
                        required(settings, S3RawdataClientInitializer.SECRET_ACCESS_KEY), null));
            case ANONYMOUS_KIND:
                return ANONYMOUS;
            case PROFILE_KIND:
                String profile = required(settings, S3RawdataClientInitializer.PROFILE);
                return new Lazy("profile " + profile, () -> sources.profile(profile, new HashSet<>()));
            default: // "default", as checkKind allows no other
                return new Lazy("the default chain", sources::chain);
        }
    }

    /**
     * Checks a value of {@code s3.credentials}, before anything is looked up for it.
     *
     * @param kind the value
     * @throws IllegalArgumentException if it is not default, profile, static or anonymous
     */
    static void checkKind(String kind) {
        if (!Set.of("default", PROFILE_KIND, STATIC_KIND, ANONYMOUS_KIND).contains(kind)) {
            throw new IllegalArgumentException("Configuration '" + S3RawdataClientInitializer.CREDENTIALS
                    + "' must be default, profile, static or anonymous: " + kind);
        }
    }

    private static String required(UnaryOperator<String> settings, String key) {
        String value = settings.apply(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Configuration '" + key + "' is required");
        }
        return value;
    }

    /**
     * Credentials that never change.
     *
     * @param credentials the credentials
     * @return them
     */
    static S3Credentials fixed(S3Signer.Credentials credentials) {
        return new S3Credentials() {
            @Override
            Optional<S3Signer.Credentials> get() {
                return Optional.of(credentials);
            }

            @Override
            public String toString() {
                return credentials.toString();
            }
        };
    }

    /**
     * Credentials a source gives, and when they expire (null: never).
     */
    record Fetched(S3Signer.Credentials credentials, Instant expiration) {
    }

    /**
     * Where temporary credentials are fetched from.
     */
    interface Source {
        /**
         * Fetches credentials.
         *
         * @return them, and when they expire
         * @throws IOException if they cannot be had
         */
        Fetched fetch() throws IOException;
    }

    /**
     * Credentials fetched from a source and kept until shortly before they expire. One fetch runs at a time, outside
     * the lock, and every request that needs credentials meanwhile takes its outcome: the credentials, or the failure,
     * which is kept for {@link #FAILURE_KEPT} so that requests failing at once do not each ask the source again, one
     * after another, while it is down or hangs. As gcs's tokens.
     */
    static final class Refreshing extends S3Credentials {

        /** How long a failed fetch is the answer for every request, before one fetches again. */
        static final Duration FAILURE_KEPT = Duration.ofSeconds(1);

        private final String name;
        private final Source source;
        private final Clock clock;
        private Fetched kept; // guarded by this
        private Instant refreshAt; // guarded by this: when the kept ones are fetched again (null: never)
        private boolean expired; // guarded by this
        private CompletableFuture<S3Signer.Credentials> fetching; // guarded by this: the fetch in flight
        private IOException failed; // guarded by this: the last fetch's failure
        private Instant failedUntil = Instant.MIN; // guarded by this

        Refreshing(String name, Source source, Clock clock) {
            this.name = name;
            this.source = source;
            this.clock = clock;
        }

        @Override
        Optional<S3Signer.Credentials> get() throws IOException {
            while (true) {
                CompletableFuture<S3Signer.Credentials> outcome;
                boolean fetcher = false;
                synchronized (this) {
                    Instant now = clock.instant();
                    if (kept != null && !expired && (refreshAt == null || now.isBefore(refreshAt))) {
                        return Optional.of(kept.credentials());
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
                S3Signer.Credentials credentials = fetcher ? fetch(outcome) : await(outcome);
                if (credentials != null) {
                    return Optional.of(credentials);
                }
                // the fetcher was interrupted: its interrupt is its own, so this request fetches again
            }
        }

        /**
         * The outcome a fetcher that was interrupted hands its waiters: no credentials and no failure of theirs.
         */
        private static final class FetcherInterrupted extends IOException {
            private static final long serialVersionUID = 1L;

            FetcherInterrupted() {
                super("the fetching thread was interrupted");
            }
        }

        /**
         * Fetches, outside the lock, and hands the outcome to every request waiting for it.
         */
        private S3Signer.Credentials fetch(CompletableFuture<S3Signer.Credentials> outcome) throws IOException {
            try {
                Instant asked = clock.instant();
                Fetched fetched = source.fetch();
                synchronized (this) {
                    kept = fetched;
                    expired = false;
                    refreshAt = fetched.expiration() == null ? null
                            : asked.plus(lifetime(Duration.between(asked, fetched.expiration())));
                    failed = null;
                    fetching = null;
                }
                outcome.complete(fetched.credentials());
                return fetched.credentials();
            } catch (IOException | RuntimeException e) {
                if (Thread.currentThread().isInterrupted()) { // this thread's interrupt, not the source's failure
                    end(outcome, new FetcherInterrupted(), false);
                    throw e instanceof InterruptedIOException interrupted ? interrupted : interrupted(e);
                }
                IOException failure = e instanceof IOException io ? io
                        : new IOException("Fetching credentials from " + name + " failed: " + e, e);
                S3Signer.Credentials held = held();
                if (held != null) { // the kept ones are still valid: used, and the fetch tried again shortly
                    outcome.complete(held);
                    return held;
                }
                end(outcome, failure, true);
                throw failure; // the same failure the waiting requests get
            } finally {
                if (!outcome.isDone()) { // an Error: the waiting requests must not wait for ever
                    end(outcome, new IOException("Fetching credentials from " + name + " failed"), false);
                }
            }
        }

        /**
         * Ends a fetch that failed: no fetch is in flight any more, the waiting requests get the failure, and it is
         * kept for {@link #FAILURE_KEPT} if it is the source's.
         */
        private void end(CompletableFuture<S3Signer.Credentials> outcome, IOException failure, boolean keep) {
            synchronized (this) {
                fetching = null;
                if (keep) {
                    failed = failure;
                    failedUntil = clock.instant().plus(FAILURE_KEPT);
                }
            }
            outcome.completeExceptionally(failure);
        }

        /**
         * After a fetch failed: the kept credentials if they are valid beyond their last minute ({@link #STALE}, as
         * the AWS SDKs), with the next fetch {@link #FAILURE_KEPT} away; otherwise null.
         */
        private synchronized S3Signer.Credentials held() {
            Instant now = clock.instant();
            fetching = null;
            if (kept == null || expired || kept.expiration() != null && !now.isBefore(kept.expiration().minus(STALE))) {
                return null;
            }
            refreshAt = now.plus(FAILURE_KEPT);
            return kept.credentials();
        }

        private static InterruptedIOException interrupted(Exception cause) {
            InterruptedIOException interrupted = new InterruptedIOException("Interrupted while fetching credentials");
            interrupted.initCause(cause);
            return interrupted;
        }

        private static S3Signer.Credentials await(CompletableFuture<S3Signer.Credentials> outcome) throws IOException {
            try {
                return outcome.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                InterruptedIOException interrupted = new InterruptedIOException("Interrupted while waiting for credentials");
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
            return failure instanceof RefusedException ? new RefusedException(failure.getMessage(), failure)
                    : new IOException(failure.getMessage(), failure);
        }

        /**
         * How long credentials with this lifetime are used: until {@link #REFRESH_MARGIN} before they expire, or until
         * half their lifetime is over if that comes first, so short-lived ones are not fetched on every request.
         */
        static Duration lifetime(Duration expiresIn) {
            Duration half = expiresIn.dividedBy(2);
            Duration beforeExpiry = expiresIn.minus(REFRESH_MARGIN);
            return beforeExpiry.compareTo(half) > 0 ? beforeExpiry : half;
        }

        @Override
        synchronized void expire(S3Signer.Credentials refused) {
            if (kept != null && kept.credentials().equals(refused)) {
                expired = true;
            }
        }

        @Override
        public String toString() {
            return name;
        }
    }

    /**
     * Credentials whose source is found at the first request, as the AWS SDKs do: a profile is read, and the chain
     * looks for its source, only when credentials are first needed.
     */
    private static final class Lazy extends S3Credentials {
        private final String name;
        private final Finder finder;
        private final AtomicReference<S3Credentials> found = new AtomicReference<>();

        interface Finder {
            S3Credentials find() throws IOException;
        }

        Lazy(String name, Finder finder) {
            this.name = name;
            this.finder = finder;
        }

        private S3Credentials found() throws IOException {
            S3Credentials credentials = found.get();
            if (credentials == null) {
                synchronized (this) { // one look for the source, which may read files or ask an endpoint
                    credentials = found.get();
                    if (credentials == null) {
                        credentials = finder.find();
                        found.set(credentials);
                    }
                }
            }
            return credentials;
        }

        @Override
        Optional<S3Signer.Credentials> get() throws IOException {
            return found().get();
        }

        @Override
        void expire(S3Signer.Credentials refused) {
            S3Credentials credentials = found.get();
            if (credentials != null) {
                credentials.expire(refused);
            }
        }

        @Override
        public String toString() {
            S3Credentials credentials = found.get();
            return credentials == null ? name : name + ": " + credentials;
        }
    }

    /**
     * The sources, in one environment.
     */
    static final class Sources {
        private final AwsEnvironment environment;
        private final String region;
        private final S3Http http;
        private final Clock clock;

        Sources(AwsEnvironment environment, String region, S3Http http, Clock clock) {
            this.environment = environment;
            this.region = region;
            this.http = http;
            this.clock = clock;
        }

        /**
         * The first source of the default chain that applies.
         *
         * @return its credentials
         * @throws RefusedException if none applies
         */
        S3Credentials chain() throws IOException {
            List<String> tried = new ArrayList<>();
            Optional<S3Credentials> found = systemProperties();
            if (found.isPresent()) {
                return found.get();
            }
            tried.add("system properties (aws.accessKeyId)");
            found = environmentVariables();
            if (found.isPresent()) {
                return found.get();
            }
            tried.add("environment (AWS_ACCESS_KEY_ID)");
            found = webIdentityFromEnvironment();
            if (found.isPresent()) {
                return found.get();
            }
            tried.add("web identity (AWS_WEB_IDENTITY_TOKEN_FILE, AWS_ROLE_ARN)");
            String profile = environment.profileName();
            Optional<Map<String, String>> properties = AwsProfiles.read(environment).profile(profile);
            if (properties.isPresent() && hasCredentials(properties.get())) {
                return profile(profile, new HashSet<>());
            }
            tried.add("profile '" + profile + "' (" + environment.credentialsFile() + ", " + environment.configFile() + ")");
            found = container();
            if (found.isPresent()) {
                return found.get();
            }
            tried.add("container (AWS_CONTAINER_CREDENTIALS_RELATIVE_URI, AWS_CONTAINER_CREDENTIALS_FULL_URI)");
            if (environment.instanceMetadataEnabled()) {
                return instanceMetadata(); // the last: it applies wherever the metadata service answers
            }
            tried.add("EC2 instance metadata (disabled)");
            throw new RefusedException("No AWS credentials found; tried " + String.join(", ", tried));
        }

        Optional<S3Credentials> systemProperties() {
            Optional<String> id = environment.property("aws.accessKeyId");
            Optional<String> secret = environment.property("aws.secretAccessKey").or(() -> environment.property("aws.secretKey"));
            if (id.isEmpty() || secret.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(fixed(new S3Signer.Credentials(id.get(), secret.get(),
                    environment.property("aws.sessionToken").orElse(null))));
        }

        Optional<S3Credentials> environmentVariables() {
            Optional<String> id = environment.variable("AWS_ACCESS_KEY_ID");
            Optional<String> secret = environment.variable("AWS_SECRET_ACCESS_KEY");
            if (id.isEmpty() || secret.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(fixed(new S3Signer.Credentials(id.get(), secret.get(),
                    environment.variable("AWS_SESSION_TOKEN").orElse(null))));
        }

        Optional<S3Credentials> webIdentityFromEnvironment() {
            Optional<String> tokenFile = environment.variable("AWS_WEB_IDENTITY_TOKEN_FILE");
            Optional<String> role = environment.variable("AWS_ROLE_ARN");
            if (tokenFile.isEmpty() || role.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(webIdentity(tokenFile.get(), role.get(), environment.variable("AWS_ROLE_SESSION_NAME").orElse(null)));
        }

        S3Credentials webIdentity(String tokenFile, String role, String sessionName) {
            return new Refreshing("web identity " + role, () -> {
                String token;
                try {
                    token = Files.readString(environment.path(tokenFile), StandardCharsets.UTF_8).strip();
                } catch (IOException e) {
                    throw new RefusedException("Reading the web identity token " + tokenFile + " failed: " + e.getMessage(), e);
                }
                Map<String, String> form = new LinkedHashMap<>();
                form.put(ACTION, "AssumeRoleWithWebIdentity");
                form.put(VERSION, STS_VERSION);
                form.put(ROLE_ARN, role);
                form.put("RoleSessionName", sessionName != null ? sessionName : sessionName());
                form.put("WebIdentityToken", token);
                return sts(form, null);
            }, clock);
        }

        Optional<S3Credentials> container() throws IOException {
            Optional<String> relative = environment.variable("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI");
            Optional<String> full = environment.variable("AWS_CONTAINER_CREDENTIALS_FULL_URI");
            if (relative.isEmpty() && full.isEmpty()) {
                return Optional.empty();
            }
            URI uri = relative.isPresent() ? URI.create(ECS + relative.get()) : containerUri(full.get());
            return Optional.of(new Refreshing("container " + uri, () -> {
                Map<String, String> headers = new LinkedHashMap<>();
                Optional<String> tokenFile = environment.variable("AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE");
                if (tokenFile.isPresent()) {
                    try {
                        headers.put("Authorization", Files.readString(environment.path(tokenFile.get()), StandardCharsets.UTF_8).strip());
                    } catch (IOException e) {
                        throw new RefusedException("Reading the container's token " + tokenFile.get() + " failed: " + e.getMessage(), e);
                    }
                } else {
                    environment.variable("AWS_CONTAINER_AUTHORIZATION_TOKEN").ifPresent(token -> headers.put("Authorization", token));
                }
                S3Http.Response response = http.send(new S3Http.Request("GET", uri, headers, null, ENDPOINT_TIMEOUT));
                if (response.status() != 200) {
                    throw failure("The container's credentials endpoint", response);
                }
                return fromJson(JSON.readTree(response.body()), "Token", "the container's credentials endpoint");
            }, clock));
        }

        /**
         * The full URI of a container's endpoint: HTTPS anywhere, or HTTP to the loopback or the ECS and EKS
         * addresses, as the AWS SDKs allow.
         */
        static URI containerUri(String value) throws RefusedException {
            URI uri;
            try {
                uri = URI.create(value);
            } catch (IllegalArgumentException e) {
                throw new RefusedException("AWS_CONTAINER_CREDENTIALS_FULL_URI is not a URI: " + value, e);
            }
            if ("https".equalsIgnoreCase(uri.getScheme())) {
                return uri;
            }
            if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) {
                throw new RefusedException("AWS_CONTAINER_CREDENTIALS_FULL_URI must be an http or https URI: " + value);
            }
            if (CONTAINER_HOSTS.contains(uri.getHost().toLowerCase(Locale.ROOT)) || loopback(uri.getHost())) {
                return uri;
            }
            throw new RefusedException("AWS_CONTAINER_CREDENTIALS_FULL_URI over http must be the loopback, 169.254.170.2"
                    + " or 169.254.170.23: " + value);
        }

        private static boolean loopback(String host) {
            try {
                for (InetAddress address : InetAddress.getAllByName(host)) {
                    if (!address.isLoopbackAddress()) {
                        return false;
                    }
                }
                return true;
            } catch (UnknownHostException e) {
                return false;
            }
        }

        S3Credentials instanceMetadata() {
            URI base = URI.create(trimSlash(environment.property("aws.ec2MetadataServiceEndpoint")
                    .or(() -> environment.variable("AWS_EC2_METADATA_SERVICE_ENDPOINT")).orElse(IMDS)));
            return new Refreshing("EC2 instance metadata", () -> {
                Map<String, String> token = Map.of("X-aws-ec2-metadata-token", imdsToken(base));
                S3Http.Response roles = http.send(new S3Http.Request("GET",
                        base.resolve("/latest/meta-data/iam/security-credentials/"), token, null, METADATA_TIMEOUT));
                if (roles.status() != 200) {
                    throw failure("The instance metadata's role", roles);
                }
                String role = new String(roles.body(), StandardCharsets.UTF_8).strip().lines().findFirst().orElse("");
                if (role.isEmpty()) {
                    throw new RefusedException("The instance has no IAM role");
                }
                S3Http.Response credentials = http.send(new S3Http.Request("GET",
                        base.resolve("/latest/meta-data/iam/security-credentials/" + S3Signer.encode(role, false)), token,
                        null, METADATA_TIMEOUT));
                if (credentials.status() != 200) {
                    throw failure("The instance metadata's credentials", credentials);
                }
                JsonNode json = JSON.readTree(credentials.body());
                if (!"Success".equals(json.path("Code").asText("Success"))) {
                    throw new RefusedException("The instance metadata answered " + json.path("Code").asText());
                }
                return fromJson(json, "Token", "the instance metadata");
            }, clock);
        }

        private String imdsToken(URI base) throws IOException {
            S3Http.Response response = http.send(new S3Http.Request("PUT", base.resolve("/latest/api/token"),
                    Map.of("X-aws-ec2-metadata-token-ttl-seconds", "21600"), new byte[0], METADATA_TIMEOUT));
            if (response.status() != 200) {
                throw failure("The instance metadata's session token (IMDSv2)", response);
            }
            return new String(response.body(), StandardCharsets.UTF_8).strip();
        }

        /**
         * The region of the instance, from its metadata.
         *
         * @return the region
         * @throws IOException if the metadata service does not answer
         */
        String instanceRegion() throws IOException {
            URI base = URI.create(trimSlash(environment.property("aws.ec2MetadataServiceEndpoint")
                    .or(() -> environment.variable("AWS_EC2_METADATA_SERVICE_ENDPOINT")).orElse(IMDS)));
            S3Http.Response response = http.send(new S3Http.Request("GET", base.resolve("/latest/meta-data/placement/region"),
                    Map.of("X-aws-ec2-metadata-token", imdsToken(base)), null, METADATA_TIMEOUT));
            if (response.status() != 200) {
                throw failure("The instance metadata's region", response);
            }
            return new String(response.body(), StandardCharsets.UTF_8).strip();
        }

        static boolean hasCredentials(Map<String, String> profile) {
            return profile.containsKey("aws_access_key_id") || profile.containsKey("role_arn")
                    || profile.containsKey(CREDENTIAL_PROCESS) || profile.containsKey("sso_start_url")
                    || profile.containsKey("sso_session");
        }

        /**
         * A profile's credentials.
         *
         * @param name     the profile
         * @param visiting the profiles whose source this is, to refuse a cycle
         * @return the credentials
         * @throws RefusedException if the profile does not exist or has no credentials this provider supports
         */
        S3Credentials profile(String name, Set<String> visiting) throws IOException {
            if (!visiting.add(name)) {
                throw new RefusedException("Profile '" + name + "' is its own source_profile, through " + visiting);
            }
            AwsProfiles profiles = AwsProfiles.read(environment);
            Map<String, String> profile = profiles.profile(name).orElseThrow(() -> new RefusedException(
                    "No profile '" + name + "' in " + environment.credentialsFile() + " or " + environment.configFile()));
            String role = profile.get("role_arn");
            if (role != null) {
                String sessionName = profile.get("role_session_name");
                if (profile.containsKey("web_identity_token_file")) {
                    return webIdentity(profile.get("web_identity_token_file"), role, sessionName);
                }
                S3Credentials source;
                if (profile.containsKey("source_profile")) {
                    String sourceName = profile.get("source_profile");
                    // a profile that is its own source holds the keys the role is assumed with
                    source = sourceName.equals(name) ? keys(name, profile) : profile(sourceName, visiting);
                } else if (profile.containsKey("credential_source")) {
                    source = credentialSource(name, profile.get("credential_source"));
                } else {
                    throw new RefusedException("Profile '" + name + "' has role_arn without source_profile,"
                            + " credential_source or web_identity_token_file");
                }
                return assumeRole(source, role, sessionName, profile.get("external_id"), profile.get("duration_seconds"));
            }
            if (AwsSso.uses(profile)) {
                AwsSso sso = AwsSso.of(name, profile, profiles, environment, http, clock);
                return new Refreshing(sso.toString(), sso, clock);
            }
            if (profile.containsKey(CREDENTIAL_PROCESS)) {
                return process(profile.get(CREDENTIAL_PROCESS));
            }
            return keys(name, profile);
        }

        private static S3Credentials keys(String name, Map<String, String> profile) throws RefusedException {
            String id = profile.get("aws_access_key_id");
            String secret = profile.get("aws_secret_access_key");
            if (id == null || id.isEmpty() || secret == null || secret.isEmpty()) {
                throw new RefusedException("Profile '" + name + "' has no credentials (aws_access_key_id and"
                        + " aws_secret_access_key, role_arn, credential_process or SSO)");
            }
            String token = profile.get("aws_session_token");
            return fixed(new S3Signer.Credentials(id, secret, token == null || token.isEmpty() ? null : token));
        }

        private S3Credentials credentialSource(String profile, String source) throws IOException {
            switch (source) {
                case "Environment":
                    return environmentVariables().orElseThrow(() -> new RefusedException("Profile '" + profile
                            + "' takes its source credentials from the environment, which has none (AWS_ACCESS_KEY_ID)"));
                case "Ec2InstanceMetadata":
                    return instanceMetadata();
                case "EcsContainer":
                    return container().orElseThrow(() -> new RefusedException("Profile '" + profile
                            + "' takes its source credentials from the container, which has no endpoint"
                            + " (AWS_CONTAINER_CREDENTIALS_RELATIVE_URI)"));
                default:
                    throw new RefusedException("Profile '" + profile + "' has credential_source " + source
                            + "; it must be Environment, Ec2InstanceMetadata or EcsContainer");
            }
        }

        S3Credentials assumeRole(S3Credentials source, String role, String sessionName, String externalId, String duration) {
            return new Refreshing("role " + role, () -> {
                Map<String, String> form = new LinkedHashMap<>();
                form.put(ACTION, "AssumeRole");
                form.put(VERSION, STS_VERSION);
                form.put(ROLE_ARN, role);
                form.put("RoleSessionName", sessionName != null ? sessionName : sessionName());
                if (externalId != null) {
                    form.put("ExternalId", externalId);
                }
                if (duration != null) {
                    form.put("DurationSeconds", duration);
                }
                S3Signer.Credentials signWith = source.get().orElseThrow(() -> new RefusedException(
                        "Assuming role " + role + " needs source credentials"));
                return sts(form, signWith);
            }, clock);
        }

        S3Credentials process(String command) {
            return new Refreshing(CREDENTIAL_PROCESS, () -> {
                ProcessBuilder builder = new ProcessBuilder(shell(command));
                builder.redirectError(ProcessBuilder.Redirect.INHERIT);
                Process process = builder.start();
                byte[] output;
                // credentials are a few hundred bytes, well within the pipe's buffer, so the process ends before its
                // output is read; one that writes more than the buffer holds waits, and is stopped at the timeout
                try (InputStream out = process.getInputStream()) {
                    if (!process.waitFor(PROCESS_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                        throw new RefusedException("credential_process did not end within " + PROCESS_TIMEOUT);
                    }
                    output = out.readNBytes(PROCESS_MAX_OUTPUT + 1);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    InterruptedIOException interrupted = new InterruptedIOException("Interrupted while " + CREDENTIAL_PROCESS + " ran");
                    interrupted.initCause(e);
                    throw interrupted;
                } finally {
                    process.destroyForcibly();
                }
                if (process.exitValue() != 0) {
                    throw new RefusedException("credential_process ended with status " + process.exitValue());
                }
                if (output.length > PROCESS_MAX_OUTPUT) {
                    throw new RefusedException("credential_process wrote more than " + PROCESS_MAX_OUTPUT + " bytes");
                }
                JsonNode json = JSON.readTree(output);
                if (json.path(VERSION).asInt(0) != 1) {
                    throw new RefusedException("credential_process must write Version 1, not " + json.path(VERSION));
                }
                return fromJson(json, "SessionToken", CREDENTIAL_PROCESS);
            }, clock);
        }

        /**
         * The command line that runs a {@code credential_process} command through the system's shell, named by its
         * absolute path, as the AWS CLI runs it; the command itself is the profile's, found on the PATH as there.
         */
        static List<String> shell(String command) {
            if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")) {
                String root = Optional.ofNullable(System.getenv("SystemRoot")).orElse("C:\\Windows");
                return List.of(root + "\\System32\\cmd.exe", "/C", command);
            }
            return List.of("/bin/sh", "-c", command);
        }

        private Fetched sts(Map<String, String> form, S3Signer.Credentials signWith) throws IOException {
            URI endpoint = URI.create(trimSlash(environment.variable("AWS_ENDPOINT_URL_STS")
                    .orElse("https://sts." + region + "." + S3Endpoints.domain(region))) + "/");
            StringJoiner body = new StringJoiner("&");
            form.forEach((key, value) -> body.add(S3Signer.encode(key, false) + '=' + S3Signer.encode(value, false)));
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("content-type", "application/x-www-form-urlencoded; charset=utf-8");
            if (signWith != null) {
                headers.putAll(new S3Signer(region, "sts").sign("POST", endpoint, Map.copyOf(headers),
                        S3Signer.sha256Hex(bytes), signWith, clock.instant()));
            }
            S3Http.Response response = http.send(new S3Http.Request("POST", endpoint, headers, bytes, ENDPOINT_TIMEOUT));
            if (response.status() != 200) {
                throw failure("STS " + form.get(ACTION) + " for " + form.get(ROLE_ARN), response);
            }
            S3Xml.StsCredentials credentials = S3Xml.stsCredentials(response.body());
            return new Fetched(new S3Signer.Credentials(credentials.accessKeyId(), credentials.secretAccessKey(),
                    credentials.sessionToken()), instant(credentials.expiration(), "STS"));
        }

        private String sessionName() {
            return "rawdata-client-" + clock.millis();
        }

        private static Fetched fromJson(JsonNode json, String tokenField, String source) throws RefusedException {
            String id = json.path("AccessKeyId").asText("");
            String secret = json.path("SecretAccessKey").asText("");
            if (id.isEmpty() || secret.isEmpty()) {
                throw new RefusedException("No AccessKeyId and SecretAccessKey from " + source);
            }
            String token = json.path(tokenField).asText("");
            String expiration = json.path("Expiration").asText("");
            return new Fetched(new S3Signer.Credentials(id, secret, token.isEmpty() ? null : token),
                    expiration.isEmpty() ? null : instant(expiration, source));
        }

        private static Instant instant(String value, String source) throws RefusedException {
            try {
                return OffsetDateTime.parse(value).toInstant();
            } catch (DateTimeParseException e) {
                throw new RefusedException("An unreadable expiration from " + source + ": " + value, e);
            }
        }

        /**
         * A failed answer of a credentials endpoint: a 4xx is refused (retrying does not help, except a throttled
         * request), anything else may pass.
         */
        static IOException failure(String what, S3Http.Response response) {
            S3Xml.Error error = S3Xml.error(response.body());
            String detail = error.message().codePointCount(0, error.message().length()) > MAX_DETAIL
                    ? error.message().substring(0, error.message().offsetByCodePoints(0, MAX_DETAIL)) + "…" : error.message();
            String message = what + " answered " + response.status() + (error.code().isEmpty() ? "" : " " + error.code())
                    + (detail.isEmpty() ? "" : ": " + detail);
            boolean throttled = response.status() == 429 || error.code().startsWith("Throttl");
            return response.status() >= 400 && response.status() < 500 && !throttled
                    ? new RefusedException(message) : new IOException(message);
        }

        private static String trimSlash(String value) {
            return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
        }
    }
}

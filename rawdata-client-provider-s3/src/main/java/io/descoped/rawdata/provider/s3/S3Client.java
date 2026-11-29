package io.descoped.rawdata.provider.s3;

import io.descoped.rawdata.provider.avro.AvroChecksums;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The few calls of the S3 REST API that the store needs, with no SDK: a put (conditional or not), a ranged and
 * conditional get, a head, a listing and a delete, signed with SigV4 ({@link S3Signer}) and sent by {@link S3Http}.
 * <p>
 * Every call is retried on an I/O error, a timeout, 408, 429, 5xx and S3's {@code RequestTimeout}, with gcs's
 * backoff (200 ms doubling to 5 s, a wait between half and all of that) and as many attempts as the longest waits fit
 * in the retry budget ({@code retry.max-seconds}). That is safe for all of them: reads and deletes are idempotent, a
 * metadata put is the last writer's, and a segment put is conditional, so a retry of one that succeeded fails its
 * condition (412) instead of writing twice; the store handles that. Credentials S3 says expired are fetched again
 * once, and a clock S3 says is off is corrected from its {@code Date}, once per call. An interrupted thread stops
 * retrying at once.
 * <p>
 * Over HTTPS the payload is not signed ({@code UNSIGNED-PAYLOAD}); a put carries its CRC32C
 * ({@code x-amz-checksum-crc32c}), which S3 checks. In the clear (an emulator) the payload's SHA-256 is signed, as S3
 * requires there.
 * <p>
 * Segment puts report each attempt S3 throttled (503 {@code SlowDown}, 429) or that timed out to
 * {@link #onThrottled}, so the engine runs fewer uploads at once; other calls say nothing about the bucket's upload
 * capacity.
 */
final class S3Client implements AutoCloseable {

    static final int OK = 200;
    static final int PARTIAL_CONTENT = 206;
    static final int NO_CONTENT = 204;
    static final int NOT_FOUND = 404;
    static final int CONFLICT = 409;
    static final int PRECONDITION_FAILED = 412;
    private static final int REQUEST_TIMEOUT = 408;
    private static final int TOO_MANY_REQUESTS = 429;
    private static final int SERVICE_UNAVAILABLE = 503;
    private static final int SERVER_ERROR = 500;

    /** How long a call other than a segment put may take, an attempt at a time. */
    static final Duration CALL_TIMEOUT = Duration.ofSeconds(60);

    private static final long FIRST_BACKOFF_MILLIS = 200;
    private static final long MAX_BACKOFF_MILLIS = 5_000;
    private static final Set<String> RETRYABLE_CODES = Set.of("RequestTimeout", "SlowDown", "Throttling",
            "ThrottlingException", "RequestThrottled", "InternalError", "ServiceUnavailable");
    private static final Set<String> EXPIRED_CODES = Set.of("ExpiredToken", "ExpiredTokenException",
            "TokenRefreshRequired", "RequestExpired");
    private static final String SKEWED = "RequestTimeTooSkewed";

    /**
     * Waits between attempts; the tests give one that does not.
     */
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    /**
     * What a head found.
     *
     * @param size   the object's size
     * @param eTag   its ETag, quotes included, as {@code If-Match} takes it
     * @param crc32c its CRC32C in base64, or null if S3 has none or was not asked
     */
    record Head(long size, String eTag, String crc32c) {
    }

    /**
     * A call S3 answered with an error.
     */
    static final class S3Exception extends IOException {
        private static final long serialVersionUID = 1L;
        private final int status;
        private final String code;

        S3Exception(String message, int status, String code) {
            super(message);
            this.status = status;
            this.code = code;
        }

        /**
         * The HTTP status.
         *
         * @return the status
         */
        int status() {
            return status;
        }

        /**
         * S3's error code, such as {@code NoSuchKey}, or empty if the answer had none (a head's has no body).
         *
         * @return the code
         */
        String code() {
            return code;
        }
    }

    /**
     * The bucket, where it is and how it is written.
     *
     * @param endpoint   the endpoint, such as {@code https://s3.eu-north-1.amazonaws.com}
     * @param pathStyle  whether the bucket goes in the path instead of the host
     * @param name       the bucket's name
     * @param region     the region requests are signed for
     * @param encryption the server-side encryption every put asks for ({@code AES256}, {@code aws:kms}), or null
     * @param kmsKeyId   the KMS key for {@code aws:kms}, or null for the account's default
     */
    record Bucket(URI endpoint, boolean pathStyle, String name, String region, String encryption, String kmsKeyId) {
        Bucket {
            Objects.requireNonNull(endpoint, "endpoint");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(region, "region");
        }
    }

    private final S3Http http;
    private final URI endpoint;
    private final boolean pathStyle;
    private final String bucket;
    private final S3Signer signer;
    private final S3Credentials credentials;
    private final String encryption;
    private final String kmsKeyId;
    private final long retryMillis;
    private final Sleeper sleeper;
    private final Clock clock;
    private final AtomicLong skewMillis = new AtomicLong();
    private final AtomicReference<Runnable> throttled = new AtomicReference<>(() -> { });

    /**
     * Creates a client of a bucket.
     *
     * @param http        the transport; closed with the client
     * @param bucket      the bucket
     * @param credentials the credentials; closed with the client
     * @param retryMillis the retry budget
     * @param sleeper     waits between attempts
     * @param clock       the clock requests are signed with
     */
    S3Client(S3Http http, Bucket bucket, S3Credentials credentials, long retryMillis, Sleeper sleeper, Clock clock) {
        this.http = Objects.requireNonNull(http, "http");
        this.endpoint = bucket.endpoint();
        this.pathStyle = bucket.pathStyle();
        this.bucket = bucket.name();
        this.signer = new S3Signer(bucket.region());
        this.credentials = Objects.requireNonNull(credentials, "credentials");
        this.encryption = bucket.encryption();
        this.kmsKeyId = bucket.kmsKeyId();
        this.retryMillis = retryMillis;
        this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * The bucket.
     *
     * @return its name
     */
    String bucket() {
        return bucket;
    }

    /**
     * Sets what hears of each throttled or timed-out attempt of a segment put.
     *
     * @param listener the listener
     */
    void onThrottled(Runnable listener) {
        throttled.set(Objects.requireNonNull(listener, "listener"));
    }

    /**
     * The attempts whose longest waits between them add up to at most the budget.
     *
     * @param retrySeconds the budget
     * @return the attempts, at least 1
     */
    static int maxAttempts(long retrySeconds) {
        long budget = TimeUnit.SECONDS.toMillis(retrySeconds);
        long waited = 0;
        int attempts = 1;
        for (int retry = 1; ; retry++) {
            long ceiling = backOffCeilingMillis(retry);
            if (waited + ceiling > budget) {
                return attempts;
            }
            waited += ceiling;
            attempts++;
        }
    }

    /**
     * Puts an object only if its key is free ({@code If-None-Match: *}), reporting throttled attempts.
     *
     * @param key         the key
     * @param contentType the content type
     * @param content     the bytes, sent as they are and never copied
     * @param timeout     how long an attempt may take
     * @return true if it was created, false if the key was taken (412)
     * @throws S3Exception if S3 answered another error, a 409 (another conditional put on the key in flight) too
     * @throws IOException if the call failed
     */
    boolean createIfAbsent(String key, String contentType, byte[] content, Duration timeout) throws IOException {
        Map<String, String> headers = putHeaders(contentType, content);
        headers.put("if-none-match", "*");
        S3Http.Response response = call("PUT", objectUri(key, Map.of()), headers, content, timeout, true);
        if (response.status() == OK) {
            return true;
        }
        if (response.status() == PRECONDITION_FAILED) {
            return false;
        }
        throw failure("Putting " + key, response);
    }

    /**
     * Puts an object, replacing what the key held.
     *
     * @param key         the key
     * @param contentType the content type
     * @param content     the bytes
     * @throws IOException if the call failed
     */
    void put(String key, String contentType, byte[] content) throws IOException {
        S3Http.Response response = call("PUT", objectUri(key, Map.of()), putHeaders(contentType, content), content,
                CALL_TIMEOUT, false);
        if (response.status() != OK) {
            throw failure("Putting " + key, response);
        }
    }

    private Map<String, String> putHeaders(String contentType, byte[] content) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("content-type", contentType);
        headers.put("x-amz-checksum-crc32c", AvroChecksums.crc32c(content));
        if (encryption != null) {
            headers.put("x-amz-server-side-encryption", encryption);
            if (kmsKeyId != null) {
                headers.put("x-amz-server-side-encryption-aws-kms-key-id", kmsKeyId);
            }
        }
        return headers;
    }

    /**
     * Looks an object up.
     *
     * @param key      the key
     * @param checksum whether to ask for its CRC32C
     * @return what was found, or empty for a 404 (a missing object, or a missing bucket: a head's answer has no body
     * to tell them apart)
     * @throws IOException if the call failed
     */
    Optional<Head> head(String key, boolean checksum) throws IOException {
        Map<String, String> headers = checksum ? Map.of("x-amz-checksum-mode", "ENABLED") : Map.of();
        S3Http.Response response = call("HEAD", objectUri(key, Map.of()), headers, null, CALL_TIMEOUT, false);
        if (response.status() == NOT_FOUND) {
            return Optional.empty();
        }
        if (response.status() != OK) {
            throw failure("Looking up " + key, response);
        }
        long size;
        try {
            size = Long.parseLong(response.header("content-length").orElseThrow(() -> new IOException("No Content-Length")));
        } catch (NumberFormatException e) {
            throw new IOException("Looking up " + key + " gave an unreadable Content-Length", e);
        }
        String eTag = response.header("etag").orElseThrow(() -> new IOException("Looking up " + key + " gave no ETag"));
        return Optional.of(new Head(size, eTag, response.header("x-amz-checksum-crc32c").orElse(null)));
    }

    /**
     * Gets an object, or a range of it.
     *
     * @param key     the key
     * @param range   a {@code Range} value such as {@code bytes=0-99}, or null for all
     * @param ifMatch an ETag the object must have, or null
     * @return the bytes
     * @throws S3Exception if S3 answered an error: 404 ({@code NoSuchKey} or {@code NoSuchBucket}), 412 (another
     *                     ETag), and the rest
     * @throws IOException if the call failed
     */
    byte[] get(String key, String range, String ifMatch) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        if (range != null) {
            headers.put("range", range);
        }
        if (ifMatch != null) {
            headers.put("if-match", ifMatch);
        }
        S3Http.Response response = call("GET", objectUri(key, Map.of()), headers, null, CALL_TIMEOUT, false);
        if (response.status() != OK && response.status() != PARTIAL_CONTENT) {
            throw failure("Getting " + (range == null ? "" : range + " of ") + key, response);
        }
        return response.body();
    }

    /**
     * The keys under a prefix, page by page, decoded.
     *
     * @param prefix    the prefix
     * @param delimiter a delimiter, so keys below a further one are left out, or null
     * @param maxKeys   at most this many, from one page; 0 for all, from every page
     * @return the keys
     * @throws S3Exception if S3 answered an error, such as {@code NoSuchBucket}
     * @throws IOException if the call failed
     */
    List<String> list(String prefix, String delimiter, int maxKeys) throws IOException {
        List<String> keys = new ArrayList<>();
        String token = null;
        do {
            Map<String, String> query = new LinkedHashMap<>();
            query.put("list-type", "2");
            query.put("encoding-type", "url");
            query.put("prefix", prefix);
            if (delimiter != null) {
                query.put("delimiter", delimiter);
            }
            if (maxKeys > 0) {
                query.put("max-keys", String.valueOf(maxKeys));
            }
            if (token != null) {
                query.put("continuation-token", token);
            }
            S3Http.Response response = call("GET", bucketUri(query), Map.of(), null, CALL_TIMEOUT, false);
            if (response.status() != OK) {
                throw failure("Listing " + prefix, response);
            }
            S3Xml.ListPage page = S3Xml.listPage(response.body());
            keys.addAll(page.keys());
            token = maxKeys > 0 ? null : page.nextToken();
        } while (token != null);
        return keys;
    }

    /**
     * Deletes an object; one that does not exist counts as deleted, as S3 answers.
     *
     * @param key the key
     * @throws IOException if the call failed
     */
    void delete(String key) throws IOException {
        S3Http.Response response = call("DELETE", objectUri(key, Map.of()), Map.of(), null, CALL_TIMEOUT, false);
        if (response.status() != NO_CONTENT && response.status() != OK) {
            throw failure("Deleting " + key, response);
        }
    }

    /**
     * An object's URI, the key encoded once.
     *
     * @param key   the key
     * @param query the query, or empty
     * @return the URI
     */
    URI objectUri(String key, Map<String, String> query) {
        return uri("/" + S3Signer.encode(key, true), query);
    }

    /**
     * The bucket's URI, for a listing.
     *
     * @param query the query
     * @return the URI
     */
    URI bucketUri(Map<String, String> query) {
        return uri(pathStyle ? "" : "/", query);
    }

    private URI uri(String path, Map<String, String> query) {
        StringBuilder uri = new StringBuilder(endpoint.getScheme()).append("://");
        String base = endpoint.getRawPath() == null ? "" : endpoint.getRawPath();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (pathStyle) {
            uri.append(endpoint.getRawAuthority()).append(base).append('/').append(S3Signer.encode(bucket, false));
        } else {
            uri.append(bucket).append('.').append(endpoint.getRawAuthority()).append(base);
        }
        uri.append(path);
        if (!query.isEmpty()) {
            StringJoiner encoded = new StringJoiner("&", "?", "");
            query.forEach((name, value) -> encoded.add(S3Signer.encode(name, false) + '=' + S3Signer.encode(value, false)));
            uri.append(encoded);
        }
        return URI.create(uri.toString());
    }

    /** What follows an attempt. */
    private enum Next {
        /** Its answer stands. */
        DONE,
        /** Another attempt at once: credentials fetched again, or the clock corrected. */
        AT_ONCE,
        /** Another attempt after a wait. */
        AFTER_WAIT
    }

    /**
     * A call and what its attempts have done so far.
     */
    private static final class Call {
        final String method;
        final URI uri;
        final Map<String, String> headers;
        final byte[] body;
        final Duration timeout;
        final boolean reported;
        boolean refreshed;
        boolean corrected;
        long budgeted; // the longest the waits so far could be
        S3Http.Response response;

        Call(String method, URI uri, Map<String, String> headers, byte[] body, Duration timeout, boolean reported) {
            this.method = method;
            this.uri = uri;
            this.headers = headers;
            this.body = body;
            this.timeout = timeout;
            this.reported = reported;
        }
    }

    /**
     * Sends a call with its retries, and gives the answer that stands: a success, an error not worth retrying, or the
     * last attempt's.
     *
     * @param reported whether throttled and timed-out attempts are reported (segment puts)
     */
    private S3Http.Response call(String method, URI uri, Map<String, String> headers, byte[] body, Duration timeout,
                                 boolean reported) throws IOException {
        Call call = new Call(method, uri, headers, body, timeout, reported);
        for (int attempt = 1; ; attempt++) {
            long ceiling = backOffCeilingMillis(attempt);
            boolean last = call.budgeted + ceiling > retryMillis; // the budget is spent: this attempt's outcome stands
            Next next = attempt(call, last);
            if (next == Next.DONE) {
                return call.response;
            }
            if (next == Next.AFTER_WAIT) {
                sleep(ThreadLocalRandom.current().nextLong(ceiling / 2, ceiling + 1));
                call.budgeted += ceiling;
            }
        }
    }

    /**
     * One attempt of a call.
     */
    private Next attempt(Call call, boolean last) throws IOException {
        Optional<S3Signer.Credentials> used;
        try {
            used = credentials.get();
        } catch (S3Credentials.RefusedException | InterruptedIOException e) {
            throw e; // set up wrong, or refused: another attempt does not help
        } catch (IOException e) { // the source is down: retried as the call, never reported as throttling
            throwUnlessRetried(e, last);
            return Next.AFTER_WAIT;
        }
        try {
            S3Http.Response response = http.send(signed(call.method, call.uri, call.headers, call.body, call.timeout,
                    used.orElse(null)));
            return answered(call, response, used.orElse(null), last);
        } catch (HttpTimeoutException e) {
            if (call.reported) {
                throttled.get().run();
            }
            throwUnlessRetried(e, last);
        } catch (InterruptedIOException e) {
            throw e;
        } catch (IOException e) {
            throwUnlessRetried(e, last);
        }
        return Next.AFTER_WAIT;
    }

    /**
     * What an answer means for the call.
     */
    private Next answered(Call call, S3Http.Response response, S3Signer.Credentials used, boolean last) {
        int status = response.status();
        if (call.reported && (status == SERVICE_UNAVAILABLE || status == TOO_MANY_REQUESTS)) {
            throttled.get().run();
        }
        call.response = response;
        if (status < 300) {
            return Next.DONE;
        }
        String code = S3Xml.error(response.body()).code();
        if (used != null && !call.refreshed && EXPIRED_CODES.contains(code)) {
            credentials.expire(used); // once more at once, with credentials fetched again
            call.refreshed = true;
            return Next.AT_ONCE;
        }
        if (!call.corrected && SKEWED.equals(code) && correctClock(response)) {
            call.corrected = true; // once more at once, signed with S3's time
            return Next.AT_ONCE;
        }
        return !retryable(status, code) || last ? Next.DONE : Next.AFTER_WAIT;
    }

    private static void throwUnlessRetried(IOException e, boolean last) throws IOException {
        if (last || Thread.currentThread().isInterrupted()) {
            throw e; // an interrupted call stops at once instead of spending its attempts
        }
    }

    private S3Http.Request signed(String method, URI uri, Map<String, String> headers, byte[] body, Duration timeout,
                                  S3Signer.Credentials used) {
        Map<String, String> all = new LinkedHashMap<>(headers);
        if (used != null) {
            boolean tls = "https".equalsIgnoreCase(uri.getScheme());
            byte[] signedBody = body == null ? new byte[0] : body;
            String payloadHash = tls ? S3Signer.UNSIGNED_PAYLOAD : S3Signer.sha256Hex(signedBody);
            all.putAll(signer.sign(method, uri, headers, payloadHash, used, now()));
        }
        return new S3Http.Request(method, uri, all, body, timeout);
    }

    private Instant now() {
        return clock.instant().plusMillis(skewMillis.get());
    }

    /**
     * Takes the clock's offset from S3's {@code Date}.
     *
     * @return true if the answer had a readable date
     */
    private boolean correctClock(S3Http.Response response) {
        Optional<String> date = response.header("date");
        if (date.isEmpty()) {
            return false;
        }
        try {
            Instant server = ZonedDateTime.parse(date.get(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            skewMillis.set(server.toEpochMilli() - clock.millis());
            return true;
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    static boolean retryable(int status, String code) {
        return status == REQUEST_TIMEOUT || status == TOO_MANY_REQUESTS || status >= SERVER_ERROR
                || RETRYABLE_CODES.contains(code);
    }

    private static long backOffCeilingMillis(int attempt) {
        return Math.min(MAX_BACKOFF_MILLIS, FIRST_BACKOFF_MILLIS << Math.min(attempt - 1, 20));
    }

    private void sleep(long millis) throws InterruptedIOException {
        try {
            sleeper.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            InterruptedIOException interrupted = new InterruptedIOException("Interrupted while waiting to retry a call to S3");
            interrupted.initCause(e);
            throw interrupted;
        }
    }

    /**
     * An error answer as an exception naming the call, S3's code and message.
     */
    static S3Exception failure(String what, S3Http.Response response) {
        S3Xml.Error error = S3Xml.error(response.body());
        StringBuilder message = new StringBuilder(what).append(" failed: ").append(response.status());
        if (!error.code().isEmpty()) {
            message.append(' ').append(error.code());
        }
        if (!error.message().isEmpty()) {
            message.append(": ").append(error.message());
        } else if (error.code().isEmpty() && response.body().length > 0) {
            message.append(": ").append(new String(response.body(), StandardCharsets.UTF_8));
        }
        if (!error.requestId().isEmpty()) {
            message.append(" (request ").append(error.requestId()).append(')');
        }
        return new S3Exception(message.toString(), response.status(), error.code());
    }

    @Override
    public void close() {
        try {
            http.close();
        } finally {
            credentials.close();
        }
    }

    @Override
    public String toString() {
        return "S3Client{bucket=" + bucket + ", endpoint=" + endpoint + ", credentials=" + credentials + '}';
    }
}

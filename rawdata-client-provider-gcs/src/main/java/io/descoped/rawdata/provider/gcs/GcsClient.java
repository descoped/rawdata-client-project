package io.descoped.rawdata.provider.gcs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.descoped.rawdata.provider.avro.AvroChecksums;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.OptionalLong;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * The few calls of the GCS JSON API (v1) that the store needs, on the JDK's {@link HttpClient}: a media upload with a
 * generation precondition, a download, an object's generation, a listing and a delete.
 * <p>
 * Every call is retried on an I/O error and on 408, 429 and 5xx, with exponential backoff and jitter (200 ms doubling to
 * 5 s, a wait between half and all of that), with as many attempts as the longest waits fit in the retry budget
 * ({@code retry.max-seconds}, default 60: 16 attempts), counted as s3 counts them. That is safe for
 * all of them: reads and deletes are idempotent, and every upload carries a generation precondition, so a retry of an
 * upload that succeeded fails its precondition instead of writing twice; the caller handles that.
 */
final class GcsClient {

    static final String DEFAULT_ENDPOINT = "https://storage.googleapis.com";

    private static final String AUTHORIZATION = "Authorization";
    private static final String DOWNLOADING = "Downloading ";
    private static final int OK = 200;
    private static final int NO_CONTENT = 204;
    private static final int PARTIAL_CONTENT = 206;
    private static final int UNAUTHORIZED = 401;
    private static final int NOT_FOUND = 404;
    private static final int RANGE_NOT_SATISFIABLE = 416;
    private static final int PRECONDITION_FAILED = 412;
    private static final int TOO_MANY_REQUESTS = 429;
    private static final int SERVICE_UNAVAILABLE = 503;
    static final long DEFAULT_RETRY_MILLIS = TimeUnit.SECONDS.toMillis(60);
    private static final long FIRST_BACKOFF_MILLIS = 200;
    private static final long MAX_BACKOFF_MILLIS = 5_000;
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(5);
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Waits between attempts; a test passes one that does not sleep.
     */
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final GcsHttp http;
    private final String endpoint;
    private final GcsCredentials credentials;
    private final Sleeper sleeper;
    private final long retryMillis;
    private final AtomicReference<Runnable> throttled = new AtomicReference<>(() -> { });

    /**
     * Creates a client.
     *
     * @param endpoint    the API's root, {@link #DEFAULT_ENDPOINT} or an emulator's, without a trailing {@code /}
     * @param credentials what authorizes the requests
     */
    GcsClient(String endpoint, GcsCredentials credentials) {
        this(defaultHttp(), endpoint, credentials);
    }

    GcsClient(HttpClient http, String endpoint, GcsCredentials credentials) {
        this(http, endpoint, credentials, DEFAULT_RETRY_MILLIS);
    }

    GcsClient(HttpClient http, String endpoint, GcsCredentials credentials, long retryMillis) {
        this(http, endpoint, credentials, TimeUnit.MILLISECONDS::sleep, retryMillis);
    }

    GcsClient(HttpClient http, String endpoint, GcsCredentials credentials, Sleeper sleeper, long retryMillis) {
        this(GcsHttp.of(http), endpoint, credentials, sleeper, retryMillis);
    }

    GcsClient(GcsHttp http, String endpoint, GcsCredentials credentials, long retryMillis) {
        this(http, endpoint, credentials, TimeUnit.MILLISECONDS::sleep, retryMillis);
    }

    private GcsClient(GcsHttp http, String endpoint, GcsCredentials credentials, Sleeper sleeper, long retryMillis) {
        this.http = http;
        this.endpoint = endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        this.credentials = credentials;
        this.sleeper = sleeper;
        this.retryMillis = retryMillis;
    }

    /**
     * The HTTP client the provider uses, with its connect timeout; its credentials share it.
     */
    static HttpClient defaultHttp() {
        return HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    }

    /**
     * Uploads an object in one request, if its generation is the given one.
     *
     * @param generation the object's current generation, or 0 for "only if there is no such object"
     * @param segment    true for a segment: its throttled attempts are reported ({@link #onThrottled})
     * @return true if it was written; false if the precondition failed
     */
    boolean upload(String bucket, String object, String contentType, byte[] content, long generation, boolean segment)
            throws IOException {
        URI uri = URI.create(endpoint + "/upload/storage/v1/b/" + encode(bucket) + "/o?uploadType=media&name=" + encode(object)
                + "&ifGenerationMatch=" + generation);
        String hash = "crc32c=" + AvroChecksums.crc32c(content); // GCS refuses the upload (400) if the bytes it got differ
        HttpResponse<byte[]> response = send(() -> HttpRequest.newBuilder(uri)
                .header("Content-Type", contentType)
                .header("X-Goog-Hash", hash)
                .POST(HttpRequest.BodyPublishers.ofByteArray(content)), segment);
        if (response.statusCode() == PRECONDITION_FAILED) {
            return false;
        }
        expect(response, "Uploading " + object);
        return true;
    }

    /**
     * Downloads an object.
     *
     * @return its content, or empty if there is no such object
     */
    Optional<byte[]> download(String bucket, String object) throws IOException {
        URI uri = URI.create(objectUri(bucket, object) + "?alt=media");
        HttpResponse<byte[]> response = send(() -> HttpRequest.newBuilder(uri).GET());
        if (response.statusCode() == NOT_FOUND) {
            return Optional.empty();
        }
        expect(response, DOWNLOADING + object);
        return Optional.of(response.body());
    }

    /**
     * An object's generation, size and checksum.
     *
     * @param generation the generation
     * @param size       the size in bytes
     * @param crc32c     the CRC32C as GCS gives it (base64 of the 4 bytes, big-endian), or null if it gave none
     */
    record ObjectInfo(long generation, long size, String crc32c) {
    }

    /**
     * The first bytes of an object (as many as were asked for, or all of a smaller object), with the generation they
     * are of and the object's size, as the response named them; equal by the bytes' content.
     */
    record ObjectStart(long generation, long size, byte[] start) {
        @Override
        public boolean equals(Object other) {
            return other instanceof ObjectStart that && generation == that.generation && size == that.size
                    && Arrays.equals(start, that.start);
        }

        @Override
        public int hashCode() {
            return 31 * Objects.hash(generation, size) + Arrays.hashCode(start);
        }

        @Override
        public String toString() {
            return "ObjectStart[generation=" + generation + ", size=" + size + ", start=" + start.length + " bytes]";
        }
    }

    /**
     * Registers what to do when GCS throttles a segment upload (429, 503) or it times out, on any attempt. Other
     * requests are not reported: they say nothing about the bucket's upload capacity.
     */
    void onThrottled(Runnable listener) {
        this.throttled.set(listener);
    }

    /**
     * The object's generation and size.
     *
     * @return them, or empty if there is no such object
     */
    Optional<ObjectInfo> info(String bucket, String object) throws IOException {
        URI uri = URI.create(objectUri(bucket, object) + "?fields=generation,size,crc32c");
        HttpResponse<byte[]> response = send(() -> HttpRequest.newBuilder(uri).GET());
        if (response.statusCode() == NOT_FOUND) {
            return Optional.empty();
        }
        expect(response, "Reading the metadata of " + object);
        JsonNode json = JSON.readTree(response.body());
        JsonNode crc32c = json.path("crc32c");
        return Optional.of(new ObjectInfo(number(json, "generation", object), number(json, "size", object),
                crc32c.isTextual() ? crc32c.asText() : null));
    }

    private static long number(JsonNode json, String field, String object) throws IOException {
        JsonNode value = json.path(field);
        if (value.isMissingNode() || value.isNull()) {
            throw new IOException("GCS returned no " + field + " for " + object);
        }
        return value.isNumber() ? value.asLong() : Long.parseLong(value.asText()); // GCS sends int64 as a string
    }

    /**
     * Downloads the first bytes of the object's current generation, and learns which generation and size that is from
     * the response's {@code x-goog-generation} and {@code Content-Range}: one request instead of a metadata read and a
     * ranged one.
     *
     * @param length how many bytes to read at most
     * @return the start, or empty if there is no such object
     */
    Optional<ObjectStart> downloadStart(String bucket, String object, int length) throws IOException {
        URI uri = URI.create(objectUri(bucket, object) + "?alt=media");
        String range = "bytes=0-" + (length - 1);
        HttpResponse<byte[]> response = send(() -> HttpRequest.newBuilder(uri).header("Range", range).GET());
        int status = response.statusCode();
        if (status == NOT_FOUND) {
            return Optional.empty();
        }
        if (status == RANGE_NOT_SATISFIABLE) { // an empty object has no first byte
            return info(bucket, object).map(info -> new ObjectStart(info.generation(), info.size(), new byte[0]));
        }
        if (status != PARTIAL_CONTENT && status != OK) {
            expect(response, DOWNLOADING + range + " of " + object);
        }
        byte[] body = response.body();
        long generation = header(response, "x-goog-generation", object);
        long size;
        if (status == PARTIAL_CONTENT) {
            String contentRange = response.headers().firstValue("Content-Range").orElse("");
            int slash = contentRange.lastIndexOf('/');
            try {
                size = Long.parseLong(contentRange.substring(slash + 1).trim());
            } catch (RuntimeException e) {
                throw new IOException("GCS sent no object size for " + range + " of " + object + ": Content-Range '"
                        + contentRange + "'", e);
            }
        } else if (body.length <= length) { // the whole object, smaller than the range
            size = body.length;
        } else {
            throw new IOException("GCS sent the whole of " + object + " for " + range); // the Range header was ignored
        }
        if (body.length != Math.min(length, size)) {
            throw new IOException("GCS sent " + body.length + " bytes of " + object + " for " + range + " of " + size);
        }
        return Optional.of(new ObjectStart(generation, size, body));
    }

    private static long header(HttpResponse<?> response, String name, String object) throws IOException {
        String value = response.headers().firstValue(name).orElseThrow(() -> new IOException("GCS sent no " + name + " for " + object));
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw new IOException("GCS sent " + name + " '" + value + "' for " + object, e);
        }
    }

    /**
     * Downloads a range of one generation of an object.
     *
     * @param generation the generation; another one, or none, fails
     * @param offset     the first byte
     * @param length     how many bytes, 1 or more, within the object
     * @return the bytes
     * @throws IOException if GCS fails, or the generation is gone
     */
    byte[] downloadRange(String bucket, String object, long generation, long offset, int length) throws IOException {
        URI uri = URI.create(objectUri(bucket, object) + "?alt=media&generation=" + generation);
        String range = "bytes=" + offset + "-" + (offset + length - 1);
        HttpResponse<byte[]> response = send(() -> HttpRequest.newBuilder(uri).header("Range", range).GET());
        if (response.statusCode() == NOT_FOUND) {
            throw new IOException("Generation " + generation + " of " + object + " is gone: it was replaced or deleted");
        }
        if (response.statusCode() != PARTIAL_CONTENT) {
            expect(response, DOWNLOADING + range + " of " + object);
        }
        byte[] body = response.body();
        if (response.statusCode() == OK && (offset > 0 || body.length > length)) {
            throw new IOException("GCS sent the whole of " + object + " for " + range); // the Range header was ignored
        }
        if (body.length != length) {
            throw new IOException("GCS sent " + body.length + " bytes of " + object + " for " + range);
        }
        return body;
    }

    /**
     * The object's generation.
     *
     * @return the generation, or empty if there is no such object
     */
    OptionalLong generation(String bucket, String object) throws IOException {
        URI uri = URI.create(objectUri(bucket, object) + "?fields=generation");
        HttpResponse<byte[]> response = send(() -> HttpRequest.newBuilder(uri).GET());
        if (response.statusCode() == NOT_FOUND) {
            return OptionalLong.empty();
        }
        expect(response, "Reading the metadata of " + object);
        return OptionalLong.of(number(JSON.readTree(response.body()), "generation", object));
    }

    /**
     * Lists the names of the objects directly under a prefix (not in its sub-folders).
     *
     * @param prefix the folder, ending with {@code /}
     * @return the full names, in the order GCS lists them
     */
    List<String> list(String bucket, String prefix) throws IOException {
        List<String> names = new ArrayList<>();
        String pageToken = null;
        do {
            String query = "?prefix=" + encode(prefix) + "&delimiter=" + encode("/") + "&fields=" + encode("items(name),nextPageToken")
                    + (pageToken == null ? "" : "&pageToken=" + encode(pageToken));
            URI uri = URI.create(bucketUri(bucket) + "/o" + query);
            HttpResponse<byte[]> response = send(() -> HttpRequest.newBuilder(uri).GET());
            expect(response, "Listing " + prefix);
            JsonNode page = JSON.readTree(response.body());
            for (JsonNode item : page.path("items")) {
                names.add(item.path("name").asText());
            }
            JsonNode next = page.path("nextPageToken");
            pageToken = next.isTextual() && !next.asText().isEmpty() ? next.asText() : null;
        } while (pageToken != null);
        return names;
    }

    /**
     * Fails if the bucket cannot be listed under the prefix, for example because it does not exist (404): a cheap
     * listing of at most one object, which needs only the permission the store needs anyway.
     */
    void checkBucket(String bucket, String prefix) throws IOException {
        URI uri = URI.create(bucketUri(bucket) + "/o?prefix=" + encode(prefix) + "&maxResults=1&fields="
                + encode("nextPageToken"));
        expect(send(() -> HttpRequest.newBuilder(uri).GET()), "Listing the bucket " + bucket);
    }

    /**
     * Deletes an object.
     *
     * @return whether it was there; GCS answers a missing bucket as a missing object, so false is either
     */
    boolean delete(String bucket, String object) throws IOException {
        URI uri = URI.create(objectUri(bucket, object));
        HttpResponse<byte[]> response = send(() -> HttpRequest.newBuilder(uri).DELETE());
        if (response.statusCode() == NOT_FOUND) {
            return false;
        }
        expect(response, "Deleting " + object);
        return true;
    }

    private String bucketUri(String bucket) {
        return endpoint + "/storage/v1/b/" + encode(bucket);
    }

    /**
     * Shuts down the HTTP clients this client's configuration made; one a caller gave stays open.
     */
    void close() {
        http.close();
    }

    private String objectUri(String bucket, String object) {
        return bucketUri(bucket) + "/o/" + encode(object);
    }

    private HttpResponse<byte[]> send(Supplier<HttpRequest.Builder> request) throws IOException {
        return send(request, false);
    }

    /**
     * @param reported true if throttled attempts are reported
     */
    private HttpResponse<byte[]> send(Supplier<HttpRequest.Builder> request, boolean reported) throws IOException {
        HttpResponse<byte[]> response = sendWithRetries(request, reported);
        if (response.statusCode() == UNAUTHORIZED && credentials.authorizes()) {
            // revoked, or the clock is off: once more with a new token; only the refused token is dropped, so a
            // token another refused request fetched meanwhile is used, not fetched again
            credentials.invalidate(response.request().headers().firstValue(AUTHORIZATION).orElse(null));
            response = sendWithRetries(request, reported);
        }
        return response;
    }

    private HttpResponse<byte[]> sendWithRetries(Supplier<HttpRequest.Builder> request, boolean reported) throws IOException {
        Runnable throttledAttempt = reported ? () -> throttled.get().run() : () -> { };
        long budgeted = 0; // the longest the waits so far could be, as s3 counts its attempts
        for (int attempt = 1; ; attempt++) {
            long ceiling = backOffCeilingMillis(attempt);
            boolean last = budgeted + ceiling > retryMillis; // the budget is spent: this attempt's outcome stands
            HttpResponse<byte[]> response = attempt(request, throttledAttempt, last);
            if (response != null) {
                return response;
            }
            sleep(ThreadLocalRandom.current().nextLong(ceiling / 2, ceiling + 1));
            budgeted += ceiling;
        }
    }

    /**
     * One attempt of a request.
     *
     * @return the response, or null to try again
     */
    private HttpResponse<byte[]> attempt(Supplier<HttpRequest.Builder> request, Runnable throttledAttempt, boolean last)
            throws IOException {
        try {
            HttpResponse<byte[]> response = sendOnce(request);
            int status = response.statusCode();
            if (status == TOO_MANY_REQUESTS || status == SERVICE_UNAVAILABLE) {
                throttledAttempt.run();
            }
            return !retryable(status) || last ? response : null;
        } catch (GcsCredentials.RefusedException e) {
            throw e;
        } catch (HttpTimeoutException e) { // the bucket's; a token endpoint's timeout is a TokenException, never reported
            throttledAttempt.run();
            return retryOrThrow(e, last);
        } catch (IOException e) {
            return retryOrThrow(e, last);
        }
    }

    /**
     * Null to try again, unless this was the last attempt or the thread was interrupted (a client closing): an
     * interrupted request stops at once instead of spending its attempts.
     */
    private static HttpResponse<byte[]> retryOrThrow(IOException e, boolean last) throws IOException {
        if (last || Thread.currentThread().isInterrupted()) {
            throw e;
        }
        return null;
    }

    private HttpResponse<byte[]> sendOnce(Supplier<HttpRequest.Builder> request) throws IOException {
        HttpRequest.Builder builder = request.get().timeout(REQUEST_TIMEOUT);
        credentials.authorization().ifPresent(value -> builder.header(AUTHORIZATION, value)); // a token request is retried like the call
        try {
            return http.next().send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw interrupted(e);
        }
    }

    static boolean retryable(int status) {
        return status == 408 || status == 429 || status >= 500;
    }

    private static long backOffCeilingMillis(int attempt) {
        return Math.min(MAX_BACKOFF_MILLIS, FIRST_BACKOFF_MILLIS << Math.min(attempt - 1, 20));
    }

    private void sleep(long millis) throws InterruptedIOException {
        try {
            sleeper.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw interrupted(e);
        }
    }

    private static InterruptedIOException interrupted(InterruptedException e) {
        InterruptedIOException interrupted = new InterruptedIOException("Interrupted while calling GCS");
        interrupted.initCause(e);
        return interrupted;
    }

    private static void expect(HttpResponse<byte[]> response, String what) throws IOException {
        int status = response.statusCode();
        if (status != OK && status != NO_CONTENT) {
            throw new IOException(what + " failed: HTTP " + status + " " + message(response.body()));
        }
    }

    /**
     * The error message of a GCS error response, or the start of the body.
     */
    private static String message(byte[] body) {
        try {
            JsonNode message = JSON.readTree(body).path("error").path("message");
            if (message.isTextual()) {
                return message.asText();
            }
        } catch (IOException e) {
            // not JSON; the body itself follows
        }
        String text = new String(body, StandardCharsets.UTF_8);
        return text.length() > 200 ? text.substring(0, 200) + "…" : text;
    }

    /**
     * Percent-encodes a path segment or query value: everything but the unreserved characters of RFC 3986, so
     * {@code /} in an object name is encoded as GCS requires.
     */
    static String encode(String value) {
        StringBuilder encoded = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if (c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '.' || c == '_' || c == '~') {
                encoded.append((char) c);
            } else {
                encoded.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                        .append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
            }
        }
        return encoded.toString();
    }

    @Override
    public String toString() {
        return "GcsClient{endpoint=" + endpoint + ", credentials=" + credentials + '}';
    }
}

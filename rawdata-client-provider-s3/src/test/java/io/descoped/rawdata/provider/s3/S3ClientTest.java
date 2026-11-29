package io.descoped.rawdata.provider.s3;

import io.descoped.rawdata.provider.avro.AvroChecksums;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The S3 calls: on the wire against the JDK's HTTP server playing S3, and their retries against a scripted transport.
 */
class S3ClientTest {

    private static final S3Signer.Credentials KEYS = new S3Signer.Credentials("AKID", "secret", "token");
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-29T12:00:00Z"), ZoneOffset.UTC);
    private static final byte[] CONTENT = "segment".getBytes(StandardCharsets.UTF_8);

    private final List<Long> sleeps = new ArrayList<>();

    private S3Client client(S3Http http, URI endpoint, boolean pathStyle, S3Credentials credentials, String sse, String kms,
                            long retryMillis) {
        return new S3Client(http, new S3Client.Bucket(endpoint, pathStyle, "bucket", "eu-north-1", sse, kms), credentials,
                retryMillis, sleeps::add, CLOCK);
    }

    private S3Client client(FakeServer server) {
        return client(S3Http.urlConnection(null), server.uri(), true, S3Credentials.fixed(KEYS), null, null, 60_000);
    }

    // on the wire

    @Test
    void aConditionalPutSendsItsChecksumEncryptionAndSignature() throws IOException {
        try (FakeServer server = new FakeServer(r -> FakeServer.Answer.of(200));
             S3Client s3 = client(S3Http.urlConnection(null), server.uri(), true, S3Credentials.fixed(KEYS), "aws:kms", "alias/k", 60_000)) {
            assertTrue(s3.createIfAbsent("p/t/segments/0.avro", "avro/binary", CONTENT, Duration.ofSeconds(5)));
            FakeServer.Received put = server.last();
            assertEquals("PUT", put.method());
            assertEquals("/bucket/p/t/segments/0.avro", put.path());
            assertEquals("*", put.header("if-none-match"));
            assertEquals("avro/binary", put.header("content-type"));
            assertEquals(AvroChecksums.crc32c(CONTENT), put.header("x-amz-checksum-crc32c"));
            assertEquals("aws:kms", put.header("x-amz-server-side-encryption"));
            assertEquals("alias/k", put.header("x-amz-server-side-encryption-aws-kms-key-id"));
            assertEquals("token", put.header("x-amz-security-token"));
            assertEquals("20261129T120000Z", put.header("x-amz-date"));
            assertEquals(S3Signer.sha256Hex(CONTENT), put.header("x-amz-content-sha256"), "in the clear the body is signed");
            assertTrue(put.header("authorization").startsWith("AWS4-HMAC-SHA256 Credential=AKID/20261129/eu-north-1/s3/aws4_request"));
            assertArrayEquals(CONTENT, put.body());
        }
    }

    @Test
    void aTakenKeyIsFalseAndAConflictFails() throws IOException {
        try (FakeServer server = new FakeServer(r -> FakeServer.Answer.error(412, "PreconditionFailed"));
             S3Client s3 = client(server)) {
            assertFalse(s3.createIfAbsent("k", "avro/binary", CONTENT, Duration.ofSeconds(5)));
            server.handler(r -> FakeServer.Answer.error(409, "ConditionalRequestConflict"));
            S3Client.S3Exception conflict = assertThrows(S3Client.S3Exception.class,
                    () -> s3.createIfAbsent("k", "avro/binary", CONTENT, Duration.ofSeconds(5)));
            assertEquals(409, conflict.status());
            assertEquals("ConditionalRequestConflict", conflict.code());
            assertTrue(conflict.getMessage().contains("request req-1"), conflict.getMessage());
        }
    }

    @Test
    void aMetadataPutIsPlainAndARefusalIsNotRetried() throws IOException {
        try (FakeServer server = new FakeServer(r -> FakeServer.Answer.of(200));
             S3Client s3 = client(server)) {
            s3.put("m", "application/octet-stream", new byte[]{1});
            assertNull(server.last().header("if-none-match"));
            assertNull(server.last().header("x-amz-server-side-encryption"), "no encryption asked for");
            server.handler(r -> FakeServer.Answer.error(403, "AccessDenied"));
            S3Client.S3Exception denied = assertThrows(S3Client.S3Exception.class, () -> s3.put("m", "x", new byte[]{1}));
            assertEquals("AccessDenied", denied.code());
            assertEquals(2, server.received().size(), "a 403 is not retried");
        }
    }

    @Test
    void aHeadGivesSizeETagAndChecksumOrNothing() throws IOException {
        S3Http.Response found = new S3Http.Response(200, Map.of("Content-Length", List.of("7"), "ETag", List.of("\"abc\""),
                "x-amz-checksum-crc32c", List.of("AAAAAA==")), new byte[0]);
        Scripted http = new Scripted(found, found, response(404), response(403),
                new S3Http.Response(200, Map.of("ETag", List.of("\"e\"")), new byte[0]),
                new S3Http.Response(200, Map.of("Content-Length", List.of("x"), "ETag", List.of("\"e\"")), new byte[0]),
                new S3Http.Response(200, Map.of("Content-Length", List.of("1")), new byte[0]));
        try (S3Client s3 = client(http, URI.create("http://s3"), true, S3Credentials.fixed(KEYS), null, null, 1000)) {
            assertEquals(new S3Client.Head(7, "\"abc\"", "AAAAAA=="), s3.head("k", true).orElseThrow());
            assertEquals("ENABLED", http.requests.get(0).headers().get("x-amz-checksum-mode"));
            assertEquals("HEAD", http.requests.get(0).method());
            s3.head("k", false);
            assertNull(http.requests.get(1).headers().get("x-amz-checksum-mode"));
            assertEquals(Optional.empty(), s3.head("k", false));
            assertEquals(403, assertThrows(S3Client.S3Exception.class, () -> s3.head("k", false)).status());
            assertThrows(IOException.class, () -> s3.head("k", false), "no length");
            assertThrows(IOException.class, () -> s3.head("k", false), "an unreadable length");
            assertThrows(IOException.class, () -> s3.head("k", false), "no ETag");
        }
    }

    @Test
    void aGetSendsItsRangeAndETagAndFailsWithS3sCode() throws IOException {
        try (FakeServer server = new FakeServer(r -> FakeServer.Answer.of(206, "abc"));
             S3Client s3 = client(server)) {
            assertArrayEquals("abc".getBytes(StandardCharsets.UTF_8), s3.get("k", "bytes=0-2", "\"e\""));
            assertEquals("bytes=0-2", server.last().header("range"));
            assertEquals("\"e\"", server.last().header("if-match"));
            server.handler(r -> FakeServer.Answer.error(404, "NoSuchKey"));
            assertEquals("NoSuchKey", assertThrows(S3Client.S3Exception.class, () -> s3.get("k", null, null)).code());
            assertNull(server.last().header("range"));
            server.handler(r -> FakeServer.Answer.error(412, "PreconditionFailed"));
            assertEquals(412, assertThrows(S3Client.S3Exception.class, () -> s3.get("k", null, "\"e\"")).status());
        }
    }

    @Test
    void aListingFollowsItsPagesAndDecodesKeys() throws IOException {
        try (FakeServer server = new FakeServer(r -> r.query().contains("continuation-token")
                ? FakeServer.Answer.of(200, "<ListBucketResult><IsTruncated>false</IsTruncated><Contents><Key>p/b%20c</Key>"
                + "</Contents></ListBucketResult>")
                : FakeServer.Answer.of(200, "<ListBucketResult><IsTruncated>true</IsTruncated><NextContinuationToken>t/1=</NextContinuationToken>"
                + "<Contents><Key>p/a</Key></Contents></ListBucketResult>"));
             S3Client s3 = client(server)) {
            assertEquals(List.of("p/a", "p/b c"), s3.list("p/", "/", 0));
            FakeServer.Received second = server.last();
            assertEquals("/bucket", second.path());
            assertTrue(second.query().contains("continuation-token=t%2F1%3D"), second.query());
            assertTrue(second.query().contains("list-type=2") && second.query().contains("encoding-type=url")
                    && second.query().contains("delimiter=%2F") && second.query().contains("prefix=p%2F"), second.query());
            assertEquals(List.of("p/a"), s3.list("p/", null, 1), "one page");
            assertTrue(server.last().query().contains("max-keys=1"));
            server.handler(r -> FakeServer.Answer.error(404, "NoSuchBucket"));
            assertEquals("NoSuchBucket", assertThrows(S3Client.S3Exception.class, () -> s3.list("p/", null, 1)).code());
        }
    }

    @Test
    void aDeleteOfAnythingSucceeds() throws IOException {
        try (FakeServer server = new FakeServer(r -> FakeServer.Answer.of(204));
             S3Client s3 = client(server)) {
            s3.delete("k");
            assertEquals("DELETE", server.last().method());
            server.handler(r -> FakeServer.Answer.error(403, "AccessDenied"));
            assertThrows(S3Client.S3Exception.class, () -> s3.delete("k"));
        }
    }

    @Test
    void anonymousRequestsAreNotSigned() throws IOException {
        try (FakeServer server = new FakeServer(r -> FakeServer.Answer.of(200));
             S3Client s3 = client(S3Http.urlConnection(null), server.uri(), true, S3Credentials.ANONYMOUS, null, null, 1000)) {
            s3.put("k", "x", new byte[]{1});
            assertNull(server.last().header("authorization"));
            assertNull(server.last().header("x-amz-date"));
        }
    }

    @Test
    void urisAreVirtualHostedOrPathStyle() {
        try (S3Client virtual = client(new Scripted(), URI.create("https://s3.eu-north-1.amazonaws.com/"), false,
                S3Credentials.ANONYMOUS, null, null, 1000);
             S3Client path = client(new Scripted(), URI.create("http://localhost:9000/base/"), true, S3Credentials.ANONYMOUS,
                     null, null, 1000)) {
            assertEquals(URI.create("https://bucket.s3.eu-north-1.amazonaws.com/a%20b/c%2B.avro"), virtual.objectUri("a b/c+.avro", Map.of()));
            assertEquals(URI.create("https://bucket.s3.eu-north-1.amazonaws.com/?list-type=2"), virtual.bucketUri(Map.of("list-type", "2")));
            assertEquals(URI.create("http://localhost:9000/base/bucket/k"), path.objectUri("k", Map.of()));
            assertEquals(URI.create("http://localhost:9000/base/bucket?a=b"), path.bucketUri(Map.of("a", "b")));
        }
        assertEquals(URI.create("https://s3.cn-north-1.amazonaws.com.cn"), S3Endpoints.regional("cn-north-1"));
    }

    @Test
    void overHttpsThePayloadIsNotSigned() throws IOException {
        Scripted http = new Scripted(response(200));
        try (S3Client s3 = client(http, URI.create("https://s3.eu-north-1.amazonaws.com"), false, S3Credentials.fixed(KEYS), null, null, 1000)) {
            s3.put("k", "x", CONTENT);
        }
        assertEquals(S3Signer.UNSIGNED_PAYLOAD, http.requests.get(0).headers().get("x-amz-content-sha256"));
    }

    // retries

    @Test
    void throttlingAndServerErrorsAreRetriedAndSegmentPutsReportThrottling() throws IOException {
        Scripted http = new Scripted(error(503, "SlowDown"), error(500, "InternalError"), timeout(), response(200));
        AtomicInteger throttled = new AtomicInteger();
        try (S3Client s3 = client(http, URI.create("http://s3"), true, S3Credentials.fixed(KEYS), null, null, 60_000)) {
            s3.onThrottled(throttled::incrementAndGet);
            assertTrue(s3.createIfAbsent("k", "avro/binary", CONTENT, Duration.ofSeconds(1)));
        }
        assertEquals(4, http.requests.size());
        assertEquals(2, throttled.get(), "the 503 and the timeout; a 500 is not throttling");
        assertEquals(3, sleeps.size());
        assertTrue(sleeps.get(0) >= 100 && sleeps.get(0) <= 200, "half to all of 200 ms: " + sleeps);
        assertTrue(sleeps.get(2) >= 400 && sleeps.get(2) <= 800, "doubling: " + sleeps);
    }

    @Test
    void otherCallsDoNotReportThrottling() throws IOException {
        Scripted http = new Scripted(error(503, "SlowDown"), response(200));
        AtomicInteger throttled = new AtomicInteger();
        try (S3Client s3 = client(http, URI.create("http://s3"), true, S3Credentials.fixed(KEYS), null, null, 60_000)) {
            s3.onThrottled(throttled::incrementAndGet);
            s3.put("m", "x", CONTENT);
        }
        assertEquals(0, throttled.get());
    }

    @Test
    void theLastAttemptWithinTheBudgetStands() {
        Scripted http = new Scripted();
        http.always = error(503, "SlowDown");
        try (S3Client s3 = client(http, URI.create("http://s3"), true, S3Credentials.fixed(KEYS), null, null, 7_000)) {
            S3Client.S3Exception failed = assertThrows(S3Client.S3Exception.class, () -> s3.put("m", "x", CONTENT));
            assertEquals(503, failed.status());
        }
        assertEquals(S3Client.maxAttempts(7), http.requests.size());
        assertEquals(6, S3Client.maxAttempts(7), "waits of at most 0.2 + 0.4 + 0.8 + 1.6 + 3.2 s");
        assertEquals(16, S3Client.maxAttempts(60), "the default budget");
        assertEquals(1, S3Client.maxAttempts(0));
    }

    @Test
    void anIoFailureIsRetriedUntilTheBudgetIsSpent() {
        Scripted http = new Scripted();
        http.failure = new IOException("connection reset");
        try (S3Client s3 = client(http, URI.create("http://s3"), true, S3Credentials.fixed(KEYS), null, null, 1_000)) {
            IOException failed = assertThrows(IOException.class, () -> s3.get("k", null, null));
            assertEquals("connection reset", failed.getMessage());
        }
        assertEquals(S3Client.maxAttempts(1), http.requests.size());
    }

    @Test
    void anInterruptedCallStopsRetrying() {
        Scripted http = new Scripted();
        http.failure = new IOException("reset");
        http.interruptOnSend = true;
        try (S3Client s3 = client(http, URI.create("http://s3"), true, S3Credentials.fixed(KEYS), null, null, 60_000)) {
            assertThrows(IOException.class, () -> s3.get("k", null, null));
            assertTrue(Thread.interrupted(), "the flag is kept");
        }
        assertEquals(1, http.requests.size());
        S3Client.Sleeper interrupting = millis -> {
            throw new InterruptedException();
        };
        try (S3Client s3 = new S3Client(new Scripted(error(503, "SlowDown")),
                new S3Client.Bucket(URI.create("http://s3"), true, "b", "r", null, null), S3Credentials.fixed(KEYS), 60_000,
                interrupting, CLOCK)) {
            assertThrows(InterruptedIOException.class, () -> s3.get("k", null, null));
            assertTrue(Thread.interrupted());
        }
    }

    @Test
    void expiredCredentialsAreFetchedAgainOnce() throws IOException {
        Scripted http = new Scripted(error(400, "ExpiredToken"), response(200));
        List<S3Signer.Credentials> expired = new ArrayList<>();
        S3Credentials credentials = new S3Credentials() {
            private int fetched;

            @Override
            Optional<S3Signer.Credentials> get() {
                return Optional.of(new S3Signer.Credentials("AKID" + fetched, "s", null));
            }

            @Override
            void expire(S3Signer.Credentials refused) {
                expired.add(refused);
                fetched++;
            }
        };
        try (S3Client s3 = client(http, URI.create("http://s3"), true, credentials, null, null, 60_000)) {
            s3.put("k", "x", CONTENT);
        }
        assertEquals(List.of(new S3Signer.Credentials("AKID0", "s", null)), expired);
        assertTrue(http.requests.get(1).headers().get("Authorization").contains("Credential=AKID1/"));
        assertTrue(sleeps.isEmpty(), "at once");

        Scripted twice = new Scripted(error(400, "ExpiredToken"), error(400, "ExpiredToken"), response(200));
        try (S3Client s3 = client(twice, URI.create("http://s3"), true, credentials, null, null, 60_000)) {
            assertEquals("ExpiredToken", assertThrows(S3Client.S3Exception.class, () -> s3.put("k", "x", CONTENT)).code());
        }
        assertEquals(2, twice.requests.size(), "only once per call");
    }

    @Test
    void aSkewedClockIsCorrectedFromS3sDate() throws IOException {
        S3Http.Response skewed = new S3Http.Response(403, Map.of("Date", List.of("Sun, 29 Nov 2026 12:15:00 GMT")),
                "<Error><Code>RequestTimeTooSkewed</Code></Error>".getBytes(StandardCharsets.UTF_8));
        Scripted http = new Scripted(skewed, response(200), response(200));
        try (S3Client s3 = client(http, URI.create("http://s3"), true, S3Credentials.fixed(KEYS), null, null, 60_000)) {
            s3.put("k", "x", CONTENT);
            s3.put("k", "x", CONTENT);
        }
        assertEquals("20261129T120000Z", http.requests.get(0).headers().get("x-amz-date"));
        assertEquals("20261129T121500Z", http.requests.get(1).headers().get("x-amz-date"));
        assertEquals("20261129T121500Z", http.requests.get(2).headers().get("x-amz-date"), "kept for later calls");
    }

    @Test
    void credentialsThatCannotBeHadAreRetriedAndARefusalIsNot() {
        AtomicInteger asked = new AtomicInteger();
        S3Credentials down = new S3Credentials() {
            @Override
            Optional<S3Signer.Credentials> get() throws IOException {
                asked.incrementAndGet();
                throw new IOException("metadata service down");
            }
        };
        try (S3Client s3 = client(new Scripted(), URI.create("http://s3"), true, down, null, null, 1_000)) {
            assertEquals("metadata service down", assertThrows(IOException.class, () -> s3.get("k", null, null)).getMessage());
        }
        assertEquals(S3Client.maxAttempts(1), asked.get());
        S3Credentials.RefusedException refusal = new S3Credentials.RefusedException("no profile");
        S3Credentials refused = new S3Credentials() {
            @Override
            Optional<S3Signer.Credentials> get() throws IOException {
                asked.incrementAndGet();
                throw refusal;
            }
        };
        asked.set(0);
        try (S3Client s3 = client(new Scripted(), URI.create("http://s3"), true, refused, null, null, 60_000)) {
            assertSame(refusal, assertThrows(S3Credentials.RefusedException.class, () -> s3.get("k", null, null)));
        }
        assertEquals(1, asked.get());
    }

    @Test
    void whatIsRetried() {
        assertTrue(S3Client.retryable(500, ""));
        assertTrue(S3Client.retryable(503, "SlowDown"));
        assertTrue(S3Client.retryable(429, ""));
        assertTrue(S3Client.retryable(408, ""));
        assertTrue(S3Client.retryable(400, "RequestTimeout"));
        assertFalse(S3Client.retryable(400, "InvalidArgument"));
        assertFalse(S3Client.retryable(403, "AccessDenied"));
        assertFalse(S3Client.retryable(404, "NoSuchKey"));
    }

    @Test
    void closingClosesTheTransportAndTheCredentials() {
        Scripted http = new Scripted();
        AtomicInteger closed = new AtomicInteger();
        S3Credentials credentials = new S3Credentials() {
            @Override
            Optional<S3Signer.Credentials> get() {
                return Optional.empty();
            }

            @Override
            public void close() {
                closed.incrementAndGet();
            }
        };
        S3Client s3 = client(http, URI.create("http://s3"), true, credentials, null, null, 1000);
        assertTrue(s3.toString().contains("bucket=bucket"));
        s3.close();
        assertTrue(http.closed);
        assertEquals(1, closed.get());
    }

    private static S3Http.Response response(int status) {
        return new S3Http.Response(status, Map.of(), new byte[0]);
    }

    private static S3Http.Response error(int status, String code) {
        return new S3Http.Response(status, Map.of(), ("<Error><Code>" + code + "</Code></Error>").getBytes(StandardCharsets.UTF_8));
    }

    private static S3Http.Response timeout() {
        return null; // a send that times out
    }

    /**
     * A transport that answers from a script, records what it was sent, and can fail.
     */
    static final class Scripted extends S3Http {
        final List<S3Http.Request> requests = new ArrayList<>();
        private final Deque<Optional<Response>> script = new ArrayDeque<>();
        Response always;
        IOException failure;
        boolean interruptOnSend;
        boolean closed;

        Scripted(Response... answers) {
            for (Response answer : answers) {
                script.add(Optional.ofNullable(answer));
            }
        }

        @Override
        Response send(Request request) throws IOException {
            requests.add(request);
            if (interruptOnSend) {
                Thread.currentThread().interrupt();
            }
            if (failure != null) {
                throw failure;
            }
            if (script.isEmpty()) {
                return always != null ? always : response(200);
            }
            Optional<Response> next = script.poll();
            if (next.isEmpty()) {
                throw new HttpTimeoutException("timed out");
            }
            return next.get();
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}

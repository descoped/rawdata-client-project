package io.descoped.rawdata.provider.s3;

import io.descoped.rawdata.provider.avro.AvroChecksums;
import io.descoped.rawdata.api.spi.RawdataLimits;
import io.descoped.rawdata.provider.avro.AvroStore;
import io.descoped.rawdata.provider.avro.AvroUploadWindow;
import io.descoped.rawdata.provider.s3.test.S3Mock;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.ExecutableHttpRequest;
import software.amazon.awssdk.http.HttpExecuteRequest;
import software.amazon.awssdk.http.HttpExecuteResponse;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.SdkHttpResponse;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.api.BackoffStrategy;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ChecksumMode;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntPredicate;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The store's handling of the conditional put, against S3Mock.
 */
class S3AvroStoreTest {

    /**
     * A wrong bucket is an error, not an empty topic; an unreachable endpoint is an IOException after the SDK's
     * retries.
     */
    @Test
    void failuresAreIOExceptions() {
        try (S3AvroStore store = new S3AvroStore(S3Mock.client(), "no-such-bucket", "", null, null)) {
            IOException read = assertThrows(IOException.class, () -> store.read("t", 0));
            assertEquals("NoSuchBucket", errorCode(read));
            IOException exists = assertThrows(IOException.class, () -> store.exists("t", 0), "a wrong bucket is not an empty topic");
            assertEquals("NoSuchBucket", errorCode(exists));
            assertThrows(IOException.class, () -> store.create("t", 0, new byte[]{1}));
            assertThrows(IOException.class, () -> store.writeMetadata("t", "k01", new byte[]{1}));
            assertThrows(IOException.class, () -> store.metadataNames("t"));
            assertThrows(IOException.class, () -> store.readMetadata("t", "k01"));
        }
        S3Client unreachable = S3Client.builder()
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .endpointOverride(URI.create("http://127.0.0.1:1"))
                .region(Region.US_EAST_1)
                .credentialsProvider(AnonymousCredentialsProvider.create())
                .forcePathStyle(true)
                .build();
        try (S3AvroStore store = new S3AvroStore(unreachable, S3Mock.BUCKET, "", null, null)) {
            assertThrows(IOException.class, () -> store.exists("t", 0));
            assertThrows(IOException.class, () -> store.read("t", 0));
            assertThrows(IOException.class, () -> store.create("t", 0, new byte[]{1}));
            assertThrows(IOException.class, () -> store.deleteMetadata("t", "k01"));
        }
    }

    /**
     * Server-side encryption with a KMS key id goes on the put: S3Mock checks the key id against the keys it knows,
     * and refuses this one by name.
     */
    @Test
    void aKmsKeyIsSentWithThePut() throws Exception {
        String key = "arn:aws:kms:us-east-1:000000000000:key/unknown";
        try (S3AvroStore store = new S3AvroStore(S3Mock.client(), S3Mock.BUCKET, "kms-" + UUID.randomUUID() + "/",
                ServerSideEncryption.AWS_KMS, key)) {
            IOException refused = assertThrows(IOException.class, () -> store.create("t", 0, new byte[]{1}));
            assertTrue(refused.getMessage().contains(key), refused.getMessage());
            assertTrue(store.toString().contains("kms-"), store.toString());
        }
    }

    /**
     * A 409 (another conditional put on the key in flight) is asked again, after a short wait, until S3 gives the
     * outcome; S3Mock never answers 409, so a stub plays S3 here. The credentials provider is closed with the store.
     */
    @Test
    void aConflictIsAskedAgain() throws Exception {
        AtomicInteger puts = new AtomicInteger();
        AtomicBoolean credentialsClosed = new AtomicBoolean();
        S3Client conflicting = new S3Client() {
            @Override
            public PutObjectResponse putObject(PutObjectRequest request, RequestBody body) {
                if (puts.incrementAndGet() <= 2) {
                    throw (S3Exception) S3Exception.builder().statusCode(409)
                            .awsErrorDetails(AwsErrorDetails.builder().errorCode("ConditionalRequestConflict").build()).build();
                }
                return PutObjectResponse.builder().build();
            }

            @Override
            public String serviceName() {
                return "s3";
            }

            @Override
            public void close() {
                // nothing to close
            }
        };
        try (S3AvroStore store = new S3AvroStore(conflicting, "b", "", null, null, () -> credentialsClosed.set(true), null)) {
            assertTrue(store.create("t", 0, new byte[]{1}));
            assertEquals(3, puts.get());
        }
        assertTrue(credentialsClosed.get());

        S3Client alwaysConflicting = new S3Client() {
            @Override
            public PutObjectResponse putObject(PutObjectRequest request, RequestBody body) {
                puts.incrementAndGet();
                throw (S3Exception) S3Exception.builder().statusCode(409).build();
            }

            @Override
            public String serviceName() {
                return "s3";
            }

            @Override
            public void close() {
                // nothing to close
            }
        };
        puts.set(0);
        try (S3AvroStore store = new S3AvroStore(alwaysConflicting, "b", "", null, null)) {
            assertThrows(IOException.class, () -> store.create("t", 0, new byte[]{1}));
            assertEquals(11, puts.get(), "the first put and ten more");
        }
    }

    private static String errorCode(IOException e) {
        return ((AwsServiceException) e.getCause()).awsErrorDetails().errorCode();
    }

    /**
     * An opened segment reads the object it was opened on ({@code If-Match} on its ETag): once the object is replaced
     * (only by hand, the engine never replaces a segment), its reads fail instead of mixing two objects.
     *
     * @throws IOException if S3 fails
     */
    @Test
    void anOpenedSegmentIsPinnedToItsETag() throws IOException {
        S3Client s3 = S3Mock.client();
        String prefix = "pinned-" + UUID.randomUUID() + "/";
        try (S3AvroStore store = new S3AvroStore(s3, S3Mock.BUCKET, prefix, null, null)) {
            assertTrue(store.create("t", 0, new byte[]{1, 2, 3}));
            AvroStore.Segment opened = store.open("t", 0).orElseThrow();
            assertArrayEquals(new byte[]{2, 3}, opened.read(1, 2));
            s3.putObject(put -> put.bucket(S3Mock.BUCKET).key(prefix + "t/segments/0000000000000000000.avro"),
                    RequestBody.fromBytes(new byte[]{9, 9, 9}));
            assertThrows(IOException.class, () -> opened.read(0, 3));
        }
    }

    /**
     * A put that finds its key taken looks at the object's size and CRC32C before it downloads anything: another
     * writer's segment costs one HEAD; a match is confirmed byte for byte.
     *
     * @throws IOException if the store fails
     */
    @Test
    void aTakenKeyIsComparedByChecksumBeforeItIsDownloaded() throws IOException {
        byte[] mine = {1, 2, 3, 4};
        AtomicInteger gets = new AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<byte[]> stored = new java.util.concurrent.atomic.AtomicReference<>();
        S3Client taken = new S3Client() {
            @Override
            public PutObjectResponse putObject(PutObjectRequest request, RequestBody body) {
                assertEquals(AvroChecksums.crc32c(mine), request.checksumCRC32C(), "the put carries its CRC32C");
                throw (S3Exception) S3Exception.builder().statusCode(412).build();
            }

            @Override
            public HeadObjectResponse headObject(
                    HeadObjectRequest request) {
                assertEquals(ChecksumMode.ENABLED, request.checksumMode());
                return HeadObjectResponse.builder().eTag("\"e1\"")
                        .contentLength((long) stored.get().length).checksumCRC32C(AvroChecksums.crc32c(stored.get())).build();
            }

            @Override
            public ResponseBytes<GetObjectResponse> getObjectAsBytes(
                    GetObjectRequest request) {
                gets.incrementAndGet();
                assertEquals("bytes=0-3", request.range(), "compared a range at a time");
                assertEquals("\"e1\"", request.ifMatch(), "pinned to the object the HEAD saw");
                return ResponseBytes.fromByteArray(
                        GetObjectResponse.builder().build(), stored.get());
            }

            @Override
            public String serviceName() {
                return "s3";
            }

            @Override
            public void close() {
                // nothing to close
            }
        };
        try (S3AvroStore store = new S3AvroStore(taken, "b", "", null, null)) {
            stored.set(new byte[]{9, 9, 9, 9}); // another writer's, same size
            assertFalse(store.create("t", 0, mine));
            assertEquals(0, gets.get(), "told apart by its CRC32C, not downloaded");
            stored.set(mine.clone()); // our own put, its response lost
            assertTrue(store.create("t", 0, mine));
            assertEquals(1, gets.get(), "a match is confirmed byte for byte");
        }
    }

    /**
     * A taken segment larger than one range is compared range by range, each pinned to the HEAD's ETag: a match needs
     * every range, a difference in a later range is another writer's segment, and an object that changes between
     * ranges (412 on a later range) fails the create instead of being taken for either.
     *
     * @throws IOException if the test fails unexpectedly
     */
    @Test
    void aLargeTakenSegmentIsComparedRangeByRange() throws IOException {
        byte[] mine = new byte[S3AvroStore.COMPARE_RANGE + 100];
        new java.util.Random(7).nextBytes(mine);
        AtomicReference<byte[]> stored = new AtomicReference<>();
        AtomicInteger gets = new AtomicInteger();
        AtomicInteger changedAtGet = new AtomicInteger(-1);
        S3Client taken = new S3Client() {
            @Override
            public PutObjectResponse putObject(PutObjectRequest request, RequestBody body) {
                throw (S3Exception) S3Exception.builder().statusCode(412).build();
            }

            @Override
            public HeadObjectResponse headObject(HeadObjectRequest request) {
                // the same size and CRC32C as ours, so only the bytes can tell them apart
                return HeadObjectResponse.builder().eTag("\"e2\"").contentLength((long) mine.length)
                        .checksumCRC32C(AvroChecksums.crc32c(mine)).build();
            }

            @Override
            public ResponseBytes<GetObjectResponse> getObjectAsBytes(GetObjectRequest request) {
                int get = gets.getAndIncrement();
                assertEquals("\"e2\"", request.ifMatch(), "every range pinned to the object the HEAD saw");
                if (get == changedAtGet.get()) {
                    throw (S3Exception) S3Exception.builder().statusCode(412).build();
                }
                String[] bounds = request.range().substring("bytes=".length()).split("-");
                int from = Integer.parseInt(bounds[0]);
                int to = Integer.parseInt(bounds[1]);
                assertTrue(to - from + 1 <= S3AvroStore.COMPARE_RANGE, "at most one range at a time: " + request.range());
                return ResponseBytes.fromByteArray(GetObjectResponse.builder().build(),
                        Arrays.copyOfRange(stored.get(), from, to + 1));
            }

            @Override
            public String serviceName() {
                return "s3";
            }

            @Override
            public void close() {
                // nothing to close
            }
        };
        try (S3AvroStore store = new S3AvroStore(taken, "b", "", null, null)) {
            stored.set(mine.clone());
            assertTrue(store.create("t", 0, mine), "every range matches: our own segment");
            assertEquals(2, gets.get(), "two ranges");

            byte[] other = mine.clone();
            other[other.length - 1] ^= 1; // differs in the second range only
            stored.set(other);
            gets.set(0);
            assertFalse(store.create("t", 0, mine), "another writer's segment");
            assertEquals(2, gets.get());

            stored.set(mine.clone());
            gets.set(0);
            changedAtGet.set(1); // the object changes after the first range was read
            IOException changed = assertThrows(IOException.class, () -> store.create("t", 0, mine));
            assertTrue(changed.getMessage().contains("changed while it was compared"), changed.getMessage());
        }
    }

    /**
     * The interceptor reports S3's throttled responses (503 SlowDown) to segment puts, on each attempt the SDK retries,
     * and not those to other requests.
     */
    @Test
    void throttledSegmentPutsAreReported() {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger throttled = new AtomicInteger();
        SdkHttpClient http = new SdkHttpClient() {
            @Override
            public ExecutableHttpRequest prepareRequest(HttpExecuteRequest request) {
                return new ExecutableHttpRequest() {
                    @Override
                    public HttpExecuteResponse call() {
                        int status = calls.incrementAndGet() % 3 == 0 ? 200 : 503;
                        return HttpExecuteResponse.builder()
                                .response(SdkHttpResponse.builder().statusCode(status)
                                        .putHeader("Content-Length", "0").build())
                                .build();
                    }

                    @Override
                    public void abort() {
                        // nothing to abort
                    }
                };
            }

            @Override
            public void close() {
                // nothing to close
            }
        };
        S3Throttling throttling = new S3Throttling();
        throttling.onThrottled(throttled::incrementAndGet);
        try (S3Client s3 = S3Client.builder().httpClient(http).region(Region.US_EAST_1)
                .credentialsProvider(AnonymousCredentialsProvider.create())
                .endpointOverride(URI.create("http://127.0.0.1:1")).forcePathStyle(true)
                .overrideConfiguration(override -> override.addExecutionInterceptor(throttling)
                        .retryStrategy(retry -> retry.maxAttempts(5).backoffStrategy(BackoffStrategy.retryImmediately())
                                .throttlingBackoffStrategy(BackoffStrategy.retryImmediately())))
                .build()) {
            s3.headObject(head -> head.bucket("b").key("k"));
            assertEquals(3, calls.get());
            assertEquals(0, throttled.get(), "a read is not reported");
            s3.putObject(put -> put.bucket("b").key("m"), RequestBody.fromBytes(new byte[]{1}));
            assertEquals(0, throttled.get(), "nor a metadata put");
            s3.putObject(put -> put.bucket("b").key("s").ifNoneMatch("*"), RequestBody.fromBytes(new byte[]{1}));
        }
        assertEquals(9, calls.get());
        assertEquals(2, throttled.get(), "a segment put's two throttled attempts");
    }

    /**
     * Each attempt of a segment upload that timed out counts as throttling, also one a retry then saves, as in gcs; an
     * attempt of another request that timed out does not.
     */
    @Test
    void eachTimedOutAttemptOfASegmentUploadIsReported() {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger throttled = new AtomicInteger();
        S3Throttling throttling = new S3Throttling();
        throttling.onThrottled(throttled::incrementAndGet);
        // two attempts in three hang until their timeout ends them
        try (S3Client s3 = hangingS3(calls, call -> call % 3 != 0, 5, throttling)) {
            // the store gives only segment puts the publisher; the interceptor sees every request
            s3.headObject(head -> head.bucket("b").key("k").overrideConfiguration(o -> o
                    .apiCallAttemptTimeout(Duration.ofMillis(200))));
            assertEquals(0, throttled.get(), "a read is not reported");
            s3.putObject(put -> put.bucket("b").key("s").ifNoneMatch("*").overrideConfiguration(o -> o
                    .apiCallAttemptTimeout(Duration.ofMillis(200)).addMetricPublisher(throttling.timeouts())),
                    RequestBody.fromBytes(new byte[]{1}));
        }
        assertEquals(6, calls.get());
        assertEquals(2, throttled.get(), "the segment put's two timed-out attempts, though its third succeeded");
    }

    /**
     * A segment put whose every attempt times out fails, and each of its attempts is reported all the same.
     */
    @Test
    void aSegmentUploadThatOnlyTimesOutReportsEachAttempt() {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger throttled = new AtomicInteger();
        S3Throttling throttling = new S3Throttling();
        throttling.onThrottled(throttled::incrementAndGet);
        RequestBody body = RequestBody.fromBytes(new byte[]{1});
        try (S3Client s3 = hangingS3(calls, call -> true, 2, throttling)) {
            assertThrows(SdkClientException.class, () -> s3.putObject(put -> put.bucket("b").key("s").ifNoneMatch("*")
                    .overrideConfiguration(o -> o.apiCallAttemptTimeout(Duration.ofMillis(200)).addMetricPublisher(throttling.timeouts())),
                    body));
        }
        assertEquals(2, calls.get());
        assertEquals(2, throttled.get(), "both attempts of the failed put");
    }

    /**
     * The socket timeout outlasts the attempt timeout of the largest segment the limits allow, so a stalled segment
     * put ends at its attempt timeout, which is reported, and never at the socket's, which is not.
     */
    @Test
    void theSocketTimeoutOutlastsEveryAttemptTimeout() {
        long largest = AvroUploadWindow.MAX_BYTES_LIMIT + (long) RawdataLimits.MAX_PUBLISH_BYTES_CEILING;
        assertTrue(S3AvroStore.socketTimeout(largest).compareTo(S3AvroStore.attemptTimeout(largest)) > 0);
        assertTrue(S3AvroStore.socketTimeout(1).compareTo(S3AvroStore.MIN_ATTEMPT_TIMEOUT) > 0);
    }

    /**
     * A client whose HTTP calls hang, when {@code hangs} says so, until the attempt timeout interrupts them, and
     * otherwise answer 200.
     */
    private static S3Client hangingS3(AtomicInteger calls, IntPredicate hangs, int maxAttempts, S3Throttling throttling) {
        SdkHttpClient http = new SdkHttpClient() {
            @Override
            public ExecutableHttpRequest prepareRequest(HttpExecuteRequest request) {
                return new ExecutableHttpRequest() {
                    @Override
                    public HttpExecuteResponse call() throws IOException {
                        if (hangs.test(calls.incrementAndGet())) {
                            try {
                                new CountDownLatch(1).await();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new InterruptedIOException("attempt timed out");
                            }
                        }
                        return HttpExecuteResponse.builder()
                                .response(SdkHttpResponse.builder().statusCode(200).putHeader("Content-Length", "0").build())
                                .build();
                    }

                    @Override
                    public void abort() {
                        // the timeout interrupts the call
                    }
                };
            }

            @Override
            public void close() {
                // nothing to close
            }
        };
        return S3Client.builder().httpClient(http).region(Region.US_EAST_1)
                .credentialsProvider(AnonymousCredentialsProvider.create())
                .endpointOverride(URI.create("http://127.0.0.1:1")).forcePathStyle(true)
                .overrideConfiguration(override -> override.addExecutionInterceptor(throttling)
                        .retryStrategy(retry -> retry.maxAttempts(maxAttempts).backoffStrategy(BackoffStrategy.retryImmediately())))
                .build();
    }
}

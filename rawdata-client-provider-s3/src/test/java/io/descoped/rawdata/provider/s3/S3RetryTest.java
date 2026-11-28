package io.descoped.rawdata.provider.s3;

import io.descoped.rawdata.provider.avro.AvroConfiguration;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.retries.api.AcquireInitialTokenRequest;
import software.amazon.awssdk.retries.api.RefreshRetryTokenRequest;
import software.amazon.awssdk.retries.api.RetryToken;
import software.amazon.awssdk.retries.api.TokenAcquisitionFailedException;

import java.io.IOException;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The retry budget and the attempt timeouts.
 */
class S3RetryTest {

    @Test
    void theAttemptsFitTheBudget() {
        // waits of at most 0.2 + 0.4 + 0.8 + 1.6 + 3.2 = 6.2 s, then 5 s each
        assertEquals(6, S3RawdataClientInitializer.maxAttempts(7));
        assertEquals(16, S3RawdataClientInitializer.maxAttempts(60), "the default: about a minute of waiting");
    }

    /**
     * The SDK's token bucket would refuse retries for the whole client after about 100 failed attempts; with it off,
     * the 300th retry of a stream of failing requests is still allowed. The same strategy with it on is refused, which
     * shows the test can tell them apart.
     */
    @Test
    void theSdksCircuitBreakerIsOff() {
        StandardRetryStrategy off = S3RawdataClientInitializer.retryStrategy(60);
        assertEquals(300, retries(off, 300), "every retry is allowed");
        StandardRetryStrategy on = off.toBuilder().circuitBreakerEnabled(true).build();
        assertThrows(TokenAcquisitionFailedException.class, () -> retries(on, 300), "the SDK's breaker stops retries");
    }

    private static int retries(StandardRetryStrategy strategy, int wanted) {
        SdkClientException failure = SdkClientException.create("test: the store is down", new IOException("down"));
        int retries = 0;
        RetryToken token = null;
        for (int attempt = 0; retries < wanted; attempt = (attempt + 1) % strategy.maxAttempts()) {
            if (attempt == 0) { // a new request
                token = strategy.acquireInitialToken(AcquireInitialTokenRequest.create("s3")).token();
            } else {
                token = refresh(strategy, token, failure);
                retries++;
            }
        }
        return retries;
    }

    private static RetryToken refresh(StandardRetryStrategy strategy, RetryToken token, Throwable failure) {
        return strategy.refreshRetryToken(RefreshRetryTokenRequest.builder().token(token).failure(failure).build()).token();
    }

    @Test
    void aSegmentsAttemptMayTakeAsLongAsItsBytesNeedAtOneMebibyteASecond() {
        assertEquals(S3AvroStore.MIN_ATTEMPT_TIMEOUT, S3AvroStore.attemptTimeout(1));
        assertEquals(S3AvroStore.MIN_ATTEMPT_TIMEOUT, S3AvroStore.attemptTimeout(60L << 20));
        assertEquals(Duration.ofSeconds(64), S3AvroStore.attemptTimeout(64L << 20), "the default window");
        assertEquals(Duration.ofSeconds(1024), S3AvroStore.attemptTimeout(1L << 30), "the largest window");
    }

    @Test
    void aRetryBudgetBelowOneSecondIsRefused() {
        Map<String, String> none = Map.of(AvroConfiguration.RETRY_MAX_SECONDS, "0");
        assertThrows(IllegalArgumentException.class, () -> AvroConfiguration.retryMaxSeconds(none));
    }
}

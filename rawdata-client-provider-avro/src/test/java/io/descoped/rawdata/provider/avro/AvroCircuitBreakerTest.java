package io.descoped.rawdata.provider.avro;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The circuit breaker's states, on a clock the test moves.
 */
class AvroCircuitBreakerTest {

    private final AtomicLong now = new AtomicLong();
    private final AvroCircuitBreaker breaker = new AvroCircuitBreaker(3, 30, now::get);
    private final RuntimeException cause = new RuntimeException("test: the store is down");

    private void later(long seconds) {
        now.addAndGet(TimeUnit.SECONDS.toNanos(seconds));
    }

    @Test
    void itOpensAfterTheFailuresInARowAndASuccessResetsTheCount() {
        breaker.failed(cause);
        breaker.failed(cause);
        breaker.succeeded();
        breaker.failed(cause);
        breaker.failed(cause);
        assertEquals(AvroCircuitBreaker.State.CLOSED, breaker.state(), "a success between resets the count");
        assertTrue(breaker.tryStart());
        breaker.failed(cause);
        assertEquals(AvroCircuitBreaker.State.OPEN, breaker.state());
        assertTrue(breaker.isOpen());
        assertFalse(breaker.tryStart());
        assertEquals(TimeUnit.SECONDS.toNanos(30), breaker.retryInNanos());
    }

    @Test
    void afterThePauseOneTrialRunsAndItsSuccessCloses() {
        open();
        later(29);
        assertFalse(breaker.tryStart(), "still open");
        later(1);
        assertTrue(breaker.tryStart(), "the trial");
        assertEquals(AvroCircuitBreaker.State.HALF_OPEN, breaker.state());
        assertFalse(breaker.tryStart(), "one trial at a time");
        assertEquals(AvroCircuitBreaker.TRIAL_POLL_NANOS, breaker.retryInNanos());
        breaker.succeeded();
        assertEquals(AvroCircuitBreaker.State.CLOSED, breaker.state());
        assertTrue(breaker.tryStart());
        assertTrue(breaker.tryStart(), "closed: uploads run at once");
    }

    @Test
    void aFailedTrialOpensItAgainForAnotherPause() {
        open();
        later(30);
        assertTrue(breaker.tryStart());
        breaker.failed(cause);
        assertEquals(AvroCircuitBreaker.State.OPEN, breaker.state(), "one failed trial opens it, not three");
        assertFalse(breaker.tryStart());
        later(30);
        assertTrue(breaker.tryStart());
    }

    @Test
    void anAbandonedTrialLetsAnotherUploadBeTheTrial() {
        open();
        later(30);
        assertTrue(breaker.tryStart());
        breaker.abandoned();
        assertTrue(breaker.tryStart());
    }

    @Test
    void failuresThatArriveWhileItIsOpenDoNotProlongThePause() {
        open();
        later(20);
        breaker.failed(cause); // an upload that started before it opened
        later(10);
        assertTrue(breaker.tryStart(), "the pause is 30 s from when it opened");
    }

    @Test
    void whileHalfOpenOnlyTheTrialsFailureOpensItAgain() throws Exception {
        open();
        later(30);
        assertTrue(breaker.tryStart(), "this thread runs the trial");
        Thread other = new Thread(() -> breaker.failed(cause)); // an upload that started before the breaker opened
        other.start();
        other.join();
        assertEquals(AvroCircuitBreaker.State.HALF_OPEN, breaker.state(), "the trial decides");
        breaker.succeeded();
        assertEquals(AvroCircuitBreaker.State.CLOSED, breaker.state());
    }

    @Test
    void itNeedsAFailureAndASecond() {
        assertThrows(IllegalArgumentException.class, () -> new AvroCircuitBreaker(0, 30));
        assertThrows(IllegalArgumentException.class, () -> new AvroCircuitBreaker(3, 0));
    }

    private void open() {
        for (int i = 0; i < 3; i++) {
            breaker.failed(cause);
        }
        assertEquals(AvroCircuitBreaker.State.OPEN, breaker.state());
    }
}

package io.github.kaussearch;

import java.util.Random;
import java.util.function.DoubleSupplier;

/**
 * How a safe-to-repeat request is retried.
 *
 * <p>Backoff is exponential with full jitter: a fleet that failed together
 * must not retry together. A {@code Retry-After} header on a 429 is honoured
 * exactly, in place of the computed backoff.
 *
 * <p>What gets retried is not configurable here, because it is not a
 * preference. Kaus applies every write as an event on an ordered log, there
 * is no idempotency key in the API, and a connection reset cannot tell you
 * whether the request arrived — so reads and schema writes are retried and
 * document writes are not. Repeating an {@code incr} gives a number that is
 * wrong and that nothing afterwards will correct.
 */
public final class RetryPolicy {

    private final int retries;
    private final long backoffMillis;
    private final long maxBackoffMillis;
    private final DoubleSupplier jitter;

    /** Two extra attempts, starting at 100 ms and capped at 2 s. */
    public static RetryPolicy defaults() {
        return new RetryPolicy(2, 100L, 2000L, null);
    }

    /** No retrying at all. */
    public static RetryPolicy none() {
        return new RetryPolicy(0, 0L, 0L, null);
    }

    /**
     * @param retries extra attempts after the first; 0 disables retrying
     * @param backoffMillis the first backoff, doubling each attempt
     * @param maxBackoffMillis the ceiling for one backoff
     */
    public RetryPolicy(int retries, long backoffMillis, long maxBackoffMillis) {
        this(retries, backoffMillis, maxBackoffMillis, null);
    }

    private RetryPolicy(int retries, long backoffMillis, long maxBackoffMillis, DoubleSupplier jitter) {
        if (retries < 0) throw new IllegalArgumentException("retries must not be negative");
        this.retries = retries;
        this.backoffMillis = backoffMillis;
        this.maxBackoffMillis = maxBackoffMillis;
        this.jitter = jitter == null ? new Random()::nextDouble : jitter;
    }

    /** A copy with a fixed jitter source, so a test can assert the backoff. */
    RetryPolicy withJitter(DoubleSupplier jitter) {
        return new RetryPolicy(retries, backoffMillis, maxBackoffMillis, jitter);
    }

    /** Extra attempts after the first. */
    public int retries() {
        return retries;
    }

    /** How long to wait before attempt {@code attempt}, counting the first as 0. */
    long sleepMillis(int attempt, KausException last) {
        if (last != null && last.retryAfterMillis() > 0) {
            return last.retryAfterMillis();
        }
        double ceiling = backoffMillis * Math.pow(2, attempt - 1);
        if (ceiling > maxBackoffMillis) ceiling = maxBackoffMillis;
        return (long) (jitter.getAsDouble() * ceiling);
    }
}

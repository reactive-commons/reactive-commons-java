package org.reactivecommons.async.commons;

import reactor.util.retry.Retry;
import reactor.util.retry.RetryBackoffSpec;

import java.time.Duration;

/**
 * How a listener retries a message whose handler failed.
 *
 * @param withDLQRetry         whether the message is retried through a dead letter queue, which delays it by
 *                             {@code retryDelay}, instead of by the listener itself
 * @param maxRetries           how many times a message is retried before it is discarded, -1 for the default of the
 *                             strategy
 * @param retryDelay           the delay before a message is retried, in milliseconds; with a backoff, the delay
 *                             before its first retry
 * @param retryDelayMultiplier the factor applied to the delay after each retry; 1 retries at a fixed delay
 * @param maxRetryDelay        the longest delay before a retry, in milliseconds, when the delay grows
 */
public record RetryPolicy(boolean withDLQRetry, long maxRetries, int retryDelay, double retryDelayMultiplier,
                          int maxRetryDelay) {

    /**
     * @throws IllegalArgumentException when {@code retryDelayMultiplier} is lower than 1 or not finite, or when it is
     *                                  greater than 1 and {@code maxRetryDelay} is lower than {@code retryDelay}
     */
    public RetryPolicy {
        if (!Double.isFinite(retryDelayMultiplier) || retryDelayMultiplier < 1) {
            throw new IllegalArgumentException("retryDelayMultiplier must be 1 or more, but it is "
                    + retryDelayMultiplier);
        }
        if (retryDelayMultiplier > 1 && maxRetryDelay < retryDelay) {
            throw new IllegalArgumentException("maxRetryDelay (" + maxRetryDelay + " ms) must be retryDelay ("
                    + retryDelay + " ms) or more");
        }
    }

    /**
     * A policy that retries at a fixed {@code retryDelay}.
     */
    public RetryPolicy(boolean withDLQRetry, long maxRetries, int retryDelay) {
        this(withDLQRetry, maxRetries, retryDelay, 1, retryDelay);
    }

    /**
     * Whether the delay grows after each retry.
     */
    public boolean hasBackoff() {
        return retryDelayMultiplier > 1;
    }

    /**
     * The schedule of the retries made by the listener itself: a fixed {@code retryDelay}, or, with a backoff, a delay
     * that starts at {@code retryDelay} and is multiplied by {@code retryDelayMultiplier} after each retry, up to
     * {@code maxRetryDelay}.
     *
     * @param maxAttempts how many retries are made at most
     */
    public RetryBackoffSpec retrySpec(long maxAttempts) {
        final Duration firstDelay = Duration.ofMillis(retryDelay);
        if (!hasBackoff()) {
            return Retry.fixedDelay(maxAttempts, firstDelay);
        }
        return Retry.backoff(maxAttempts, firstDelay)
                .multiplier(retryDelayMultiplier)
                .maxBackoff(Duration.ofMillis(maxRetryDelay))
                .jitter(0);
    }

    /**
     * The delay before the given retry, counted from 0, as {@link #retrySpec(long)} schedules it.
     */
    public Duration delayBeforeRetry(long retry) {
        if (!hasBackoff()) {
            return Duration.ofMillis(retryDelay);
        }
        // in nanoseconds, as Reactor computes it
        final double growth = Math.pow(retryDelayMultiplier, (double) retry);
        final double delay = (double) Duration.ofMillis(retryDelay).toNanos() * growth;
        return Duration.ofNanos((long) Math.min(delay, (double) Duration.ofMillis(maxRetryDelay).toNanos()));
    }

    /**
     * How long the listener waits in total between the attempts of a message retried the given number of times.
     */
    public Duration totalRetryDelay(long retries) {
        if (!hasBackoff()) {
            return Duration.ofMillis(retryDelay).multipliedBy(retries);
        }
        Duration total = Duration.ZERO;
        for (long retry = 0; retry < retries; retry++) {
            final Duration delay = delayBeforeRetry(retry);
            if (delay.compareTo(Duration.ofMillis(maxRetryDelay)) >= 0) { // capped from here on
                return total.plus(delay.multipliedBy(retries - retry));
            }
            total = total.plus(delay);
        }
        return total;
    }
}

package org.reactivecommons.async.starter.props;

import lombok.extern.slf4j.Slf4j;
import org.reactivecommons.async.commons.RetryPolicy;
import org.reactivecommons.async.starter.exceptions.InvalidConfigurationException;

/**
 * Builds the retry policy of a domain from its properties.
 */
@Slf4j
public final class RetryPolicies {

    private RetryPolicies() {
    }

    /**
     * The retry policy of a domain, with its delay growing after each retry when {@code retryDelayMultiplier} is
     * greater than 1.
     *
     * @param domain               the domain, named in the errors
     * @param withDLQRetry         whether the messages are retried through a dead letter queue
     * @param maxRetries           the retries of a message, already resolved by the broker
     * @param retryDelay           the delay before the first retry, in milliseconds
     * @param retryDelayMultiplier the factor applied to the delay after each retry, {@code null} for 1
     * @param maxRetryDelay        the longest delay before a retry, in milliseconds, required with a multiplier greater
     *                             than 1
     * @throws InvalidConfigurationException when the multiplier is lower than 1, or when it is greater than 1 and
     *                                       {@code maxRetryDelay} is missing or lower than {@code retryDelay}
     */
    public static RetryPolicy of(String domain, boolean withDLQRetry, long maxRetries, int retryDelay,
                                 Double retryDelayMultiplier, Integer maxRetryDelay) {
        final double multiplier = retryDelayMultiplier == null ? 1 : retryDelayMultiplier;
        if (!Double.isFinite(multiplier) || multiplier < 1) {
            throw new InvalidConfigurationException("Domain " + domain + ": retryDelayMultiplier must be 1 (the "
                    + "default, a fixed delay) or more, but it is " + retryDelayMultiplier);
        }
        if (multiplier == 1) {
            if (maxRetryDelay != null) {
                log.warn("Domain {}: maxRetryDelay is ignored, its messages are retried at a fixed retryDelay of {} ms: "
                        + "set retryDelayMultiplier greater than 1 for the delay to grow", domain, retryDelay);
            }
            return new RetryPolicy(withDLQRetry, maxRetries, retryDelay);
        }
        if (maxRetryDelay == null) {
            throw new InvalidConfigurationException("Domain " + domain + ": maxRetryDelay is required when "
                    + "retryDelayMultiplier is greater than 1, to bound the delay between the retries of a message");
        }
        if (maxRetryDelay < retryDelay) {
            throw new InvalidConfigurationException("Domain " + domain + ": maxRetryDelay must be retryDelay ("
                    + retryDelay + " ms) or more, but it is " + maxRetryDelay + " ms");
        }
        return new RetryPolicy(withDLQRetry, maxRetries, retryDelay, multiplier, maxRetryDelay);
    }
}

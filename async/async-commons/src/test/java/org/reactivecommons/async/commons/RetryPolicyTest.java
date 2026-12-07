package org.reactivecommons.async.commons;

import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import reactor.test.scheduler.VirtualTimeScheduler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RetryPolicyTest {

    @Test
    void shouldRetryAtAFixedDelayByDefault() {
        RetryPolicy policy = new RetryPolicy(false, 3, 1000);

        assertThat(policy.hasBackoff()).isFalse();
        assertThat(policy).isEqualTo(new RetryPolicy(false, 3, 1000, 1, 1000));
        assertThat(waitsBetweenAttempts(policy, 3)).containsExactly(1000L, 1000L, 1000L);
        assertThat(policy.totalRetryDelay(3)).isEqualTo(Duration.ofSeconds(3));
    }

    @Test
    void shouldMultiplyTheDelayAfterEachRetryUpToItsMaximum() {
        RetryPolicy policy = new RetryPolicy(false, 6, 1000, 2, 10_000);

        assertThat(policy.hasBackoff()).isTrue();
        assertThat(waitsBetweenAttempts(policy, 6)).containsExactly(1000L, 2000L, 4000L, 8000L, 10_000L, 10_000L);
        assertThat(policy.totalRetryDelay(6)).isEqualTo(Duration.ofMillis(35_000));
    }

    @Test
    void shouldComputeTheDelayOfEveryRetryAsTheScheduleDoes() {
        RetryPolicy policy = new RetryPolicy(false, 5, 500, 1.5, 2000);

        List<Long> computed = new ArrayList<>();
        for (int retry = 0; retry < 5; retry++) {
            computed.add(policy.delayBeforeRetry(retry).toMillis());
        }

        assertThat(computed).containsExactly(500L, 750L, 1125L, 1687L, 2000L);
        assertThat(waitsBetweenAttempts(policy, 5)).isEqualTo(computed);
    }

    @Test
    void shouldNotOverflowTheTotalDelayOfManyRetries() {
        RetryPolicy policy = new RetryPolicy(false, 1_000_000, 1000, 2, 60_000);

        assertThat(policy.totalRetryDelay(1_000_000))
                .isEqualTo(Duration.ofMillis(1000 + 2000 + 4000 + 8000 + 16_000 + 32_000)
                        .plus(Duration.ofMinutes(1).multipliedBy(1_000_000 - 6)));
    }

    @Test
    void shouldRejectAMultiplierLowerThanOneOrNotFinite() {
        for (double multiplier : new double[]{0.5, 0, Double.NaN, Double.POSITIVE_INFINITY}) {
            assertThatThrownBy(() -> new RetryPolicy(false, 3, 1000, multiplier, 10_000))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("retryDelayMultiplier");
        }
    }

    @Test
    void shouldRejectABackoffWhoseMaximumDelayIsShorterThanItsFirstDelay() {
        assertThatThrownBy(() -> new RetryPolicy(false, 3, 5000, 2, 1000))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("maxRetryDelay");
    }

    /**
     * The waits, in virtual milliseconds, between the attempts of a source that always fails, retried with the
     * schedule of the policy.
     */
    private static List<Long> waitsBetweenAttempts(RetryPolicy policy, int retries) {
        VirtualTimeScheduler scheduler = VirtualTimeScheduler.create();
        List<Long> attempts = new ArrayList<>();
        Mono<Object> failing = Mono.defer(() -> {
            attempts.add(scheduler.now(TimeUnit.MILLISECONDS));
            return Mono.error(new IllegalStateException("failed"));
        });

        StepVerifier.withVirtualTime(() -> failing.retryWhen(policy.retrySpec(retries).scheduler(scheduler)),
                        () -> scheduler, Long.MAX_VALUE)
                .thenAwait(Duration.ofDays(1))
                .verifyError();

        List<Long> waits = new ArrayList<>();
        for (int i = 1; i < attempts.size(); i++) {
            waits.add(attempts.get(i) - attempts.get(i - 1));
        }
        assertThat(attempts).hasSize(retries + 1);
        return waits;
    }
}

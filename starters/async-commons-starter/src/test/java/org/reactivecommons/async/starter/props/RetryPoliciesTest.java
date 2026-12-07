package org.reactivecommons.async.starter.props;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.reactivecommons.async.commons.RetryPolicy;
import org.reactivecommons.async.starter.exceptions.InvalidConfigurationException;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RetryPoliciesTest {

    @Test
    void shouldRetryAtAFixedDelayWithoutAMultiplier() {
        RetryPolicy policy = RetryPolicies.of("accounts", true, 3, 500, null, null);

        assertThat(policy).isEqualTo(new RetryPolicy(true, 3, 500));
        assertThat(policy.hasBackoff()).isFalse();
    }

    @Test
    void shouldIgnoreTheMaxRetryDelayOfAFixedDelayWithAWarning() {
        Logger logger = (Logger) LoggerFactory.getLogger(RetryPolicies.class);
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.start();
        logger.addAppender(logged);
        try {
            RetryPolicy policy = RetryPolicies.of("accounts", false, 3, 500, 1.0, 60_000);

            assertThat(policy).isEqualTo(new RetryPolicy(false, 3, 500));
        } finally {
            logger.detachAppender(logged);
        }
        assertThat(logged.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage()).contains("accounts", "maxRetryDelay is ignored");
        });
    }

    @Test
    void shouldGrowTheDelayWithAMultiplierGreaterThanOne() {
        RetryPolicy policy = RetryPolicies.of("accounts", false, 5, 1000, 2.0, 30_000);

        assertThat(policy).isEqualTo(new RetryPolicy(false, 5, 1000, 2.0, 30_000));
        assertThat(policy.hasBackoff()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(doubles = {0.5, 0, -2, Double.NaN, Double.POSITIVE_INFINITY})
    void shouldRejectAMultiplierLowerThanOneOrNotFinite(double multiplier) {
        assertThatThrownBy(() -> RetryPolicies.of("accounts", false, 5, 1000, multiplier, 30_000))
                .isInstanceOf(InvalidConfigurationException.class)
                .hasMessageContaining("accounts").hasMessageContaining("retryDelayMultiplier");
    }

    @Test
    void shouldRequireAMaxRetryDelayWithAMultiplier() {
        assertThatThrownBy(() -> RetryPolicies.of("accounts", false, 5, 1000, 2.0, null))
                .isInstanceOf(InvalidConfigurationException.class)
                .hasMessageContaining("accounts").hasMessageContaining("maxRetryDelay is required");
    }

    @Test
    void shouldRejectAMaxRetryDelayShorterThanTheFirstDelay() {
        assertThatThrownBy(() -> RetryPolicies.of("accounts", false, 5, 1000, 2.0, 999))
                .isInstanceOf(InvalidConfigurationException.class)
                .hasMessageContaining("accounts").hasMessageContaining("maxRetryDelay must be retryDelay");
    }
}

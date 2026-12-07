package org.reactivecommons.async.kafka.metrics;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MicrometerKafkaListenerMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final MicrometerKafkaListenerMetrics metrics = new MicrometerKafkaListenerMetrics(registry, "app");

    @Test
    void shouldCountTheAttemptsCancelledByTheHandlerTimeoutByTopic() {
        metrics.handlerTimedOut("orders");
        metrics.handlerTimedOut("orders");
        metrics.handlerTimedOut("payments");

        assertThat(registry.get(MicrometerKafkaListenerMetrics.HANDLER_TIMEOUT).tags("domain", "app", "topic", "orders")
                .counter().count()).isEqualTo(2.0);
        assertThat(registry.get(MicrometerKafkaListenerMetrics.HANDLER_TIMEOUT).tags("domain", "app", "topic",
                "payments").counter().count()).isEqualTo(1.0);
    }
}

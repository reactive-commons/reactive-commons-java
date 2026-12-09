package org.reactivecommons.async.rabbit.listeners;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Delivery;
import com.rabbitmq.client.Envelope;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.reactivecommons.async.commons.DiscardNotifier;
import org.reactivecommons.async.commons.ListenerContext;
import org.reactivecommons.async.commons.RetryPolicy;
import org.reactivecommons.async.commons.communications.Message;
import org.reactivecommons.async.commons.ext.CustomReporter;
import org.reactivecommons.async.rabbit.communications.ReactiveMessageListener;
import org.reactivecommons.async.rabbit.communications.TopologyCreator;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.rabbitmq.AcknowledgableDelivery;
import reactor.rabbitmq.ConsumeOptions;
import reactor.rabbitmq.Receiver;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Retry strategy applied by {@link GenericMessageListener} when a handler fails, for every combination of
 * {@code withDLQRetry} and {@code maxRetries} documented in the RabbitMQ configuration guide:
 * <ul>
 *     <li>{@code withDLQRetry=false}, {@code maxRetries=-1} (defaults): retried indefinitely, every
 *     {@code retryDelay}, by requeueing the message.</li>
 *     <li>{@code withDLQRetry=false}, {@code maxRetries=N}: retried N times in memory, then discarded.</li>
 *     <li>{@code withDLQRetry=true}: rejected to the DLQ until {@code maxRetries} (10 when -1) dead-letterings,
 *     then discarded.</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class GenericMessageListenerRetryStrategyTest {

    private static final long DELIVERY_TAG = 7L;
    private static final int RETRY_DELAY = 50;
    private static final String DOMAIN = "test-domain";
    private static final String QUEUE = "test-queue";

    @Mock
    private Receiver receiver;
    @Mock
    private TopologyCreator topologyCreator;
    @Mock
    private DiscardNotifier discardNotifier;
    @Mock
    private CustomReporter errorReporter;

    private final Channel channel = mock(Channel.class);
    private final AtomicInteger handlerCalls = new AtomicInteger();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @Test
    void defaultConfigurationRetriesTheMessageInsteadOfDiscardingIt() throws Exception {
        start(false, -1, delivery(null));

        // retried: requeued after retryDelay, never discarded
        verify(channel, timeout(2_000)).basicNack(DELIVERY_TAG, false, true);
        verify(discardNotifier, never()).tryNotifyDiscard(any(Message.class));
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
        assertThat(handlerCalls.get()).isEqualTo(1);
    }

    @Test
    void localRetriesAreExhaustedAndThenTheMessageIsDiscarded() throws Exception {
        start(false, 2, delivery(null));

        verify(channel, timeout(2_000)).basicAck(DELIVERY_TAG, false);
        verify(discardNotifier).tryNotifyDiscard(any(Message.class));
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
        assertThat(handlerCalls.get()).as("first attempt + 2 local retries").isEqualTo(3);
        assertThat(counter("reactive_commons.consumer.retry.attempts")).isEqualTo(2.0);
        assertThat(counter("reactive_commons.consumer.retry.exhausted")).isEqualTo(1.0);
        // each attempt is its own execution sample, so retry delays do not inflate the per-attempt Timer
        assertThat(executionCount("error", "test-path")).as("one sample per attempt").isEqualTo(3L);
    }

    @Test
    void everyLocalRetryRunsItsHandlerOnTheHandlerPool() throws Exception {
        stubCollaborators(Mono.empty());
        when(receiver.consumeManualAck(anyString(), any(ConsumeOptions.class)))
                .thenReturn(Flux.just(delivery(null)).concatWith(Flux.never()));
        List<String> threads = new CopyOnWriteArrayList<>();

        new HangingListener(listener(null), 2, discardNotifier, errorReporter, message -> Mono.defer(() -> {
            threads.add(Thread.currentThread().getName());
            if (threads.size() <= 2) {
                return Mono.error(new IllegalStateException("transient failure"));
            }
            // an imperative handler: block() is refused on the non-blocking threads the retry delay runs on
            return Mono.just(Objects.requireNonNull(Mono.just("done").delayElement(Duration.ofMillis(10)).block()));
        })).startListener();

        verify(channel, timeout(2_000)).basicAck(DELIVERY_TAG, false);
        verify(discardNotifier, never()).tryNotifyDiscard(any(Message.class));
        assertThat(threads).as("first attempt + 2 local retries").hasSize(3)
                .allSatisfy(thread -> assertThat(thread).startsWith("rc-handlers"));
    }

    @Test
    void theDelayOfTheLocalRetriesGrowsWithABackoff() throws Exception {
        stubCollaborators(Mono.empty());
        when(receiver.consumeManualAck(anyString(), any(ConsumeOptions.class)))
                .thenReturn(Flux.just(delivery(null)).concatWith(Flux.never()));
        List<Long> attempts = new CopyOnWriteArrayList<>();

        // waits 100 ms, then 300 ms, then 900 ms
        new HangingListener(listener(null), new RetryPolicy(false, 3, 100, 3, 1000), discardNotifier, errorReporter,
                message -> Mono.defer(() -> {
                    attempts.add(System.nanoTime());
                    return Mono.error(new IllegalStateException("transient failure"));
                })).startListener();

        verify(channel, timeout(5_000)).basicAck(DELIVERY_TAG, false);
        verify(discardNotifier).tryNotifyDiscard(any(Message.class));
        assertThat(attempts).as("first attempt + 3 local retries").hasSize(4);
        assertThat(Duration.ofNanos(attempts.get(1) - attempts.get(0))).isBetween(Duration.ofMillis(100),
                Duration.ofMillis(300));
        assertThat(Duration.ofNanos(attempts.get(2) - attempts.get(1))).isGreaterThanOrEqualTo(Duration.ofMillis(300));
        assertThat(Duration.ofNanos(attempts.get(3) - attempts.get(2))).isGreaterThanOrEqualTo(Duration.ofMillis(900));
    }

    @Test
    void dlqRetryRejectsTheMessageToTheDlqWhileBelowTheLimit() throws Exception {
        start(true, -1, delivery(9L)); // -1 means 10 retries with DLQ

        verify(channel, timeout(2_000)).basicNack(DELIVERY_TAG, false, false);
        verify(discardNotifier, after(200).never()).tryNotifyDiscard(any(Message.class));
    }

    @Test
    void dlqRetryDiscardsTheMessageOnceTheLimitIsReached() throws Exception {
        start(true, -1, delivery(10L));

        verify(channel, timeout(2_000)).basicAck(DELIVERY_TAG, false);
        verify(discardNotifier).tryNotifyDiscard(any(Message.class));
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
    }

    @Test
    void aDiscardWhoseNotificationFailsIsRequeuedInsteadOfAcknowledged() throws Exception {
        start(false, 0, delivery(null), Mono.error(new IllegalStateException("broker blocked")));

        verify(channel, timeout(2_000)).basicNack(DELIVERY_TAG, false, true);
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
        assertThat(counter("reactive_commons.consumer.discard.notify.failed")).isEqualTo(1.0);
    }

    @Test
    void aHandlerThatExceedsItsTimeoutIsCounted() throws Exception {
        stubCollaborators(Mono.empty());
        when(receiver.consumeManualAck(anyString(), any(ConsumeOptions.class)))
                .thenReturn(Flux.just(delivery(null)).concatWith(Flux.never()));

        new HangingListener(listener(Duration.ofMillis(100)), discardNotifier, errorReporter,
                message -> Mono.never()) // its handlerTimeout must fire
                .startListener();

        verify(channel, timeout(2_000)).basicNack(DELIVERY_TAG, false, true);
        assertThat(counter("reactive_commons.consumer.handler.timeout")).isEqualTo(1.0);
        assertThat(executionCount("timeout", "test-path")).as("execution timer tagged timeout")
                .isEqualTo(1L);
        awaitInFlight(0, "no longer in flight once nacked");
    }

    @Test
    void aTimeoutRaisedByTheHandlerItselfIsNotCountedAsAHandlerTimeout() throws Exception {
        stubCollaborators(Mono.empty());
        when(receiver.consumeManualAck(anyString(), any(ConsumeOptions.class)))
                .thenReturn(Flux.just(delivery(null)).concatWith(Flux.never()));

        new HangingListener(listener(Duration.ofSeconds(30)), discardNotifier, errorReporter,
                message -> Mono.error(new TimeoutException("a downstream call of the handler timed out")))
                .startListener();

        verify(channel, timeout(2_000)).basicNack(DELIVERY_TAG, false, true);
        assertThat(outcome("handler_error")).isEqualTo(1.0);
        assertThat(counter("reactive_commons.consumer.handler.timeout")).isZero();
    }

    @Test
    void aDeliveryIsInFlightUntilItsHandlerFinishes() throws Exception {
        stubCollaborators(Mono.empty());
        when(receiver.consumeManualAck(anyString(), any(ConsumeOptions.class)))
                .thenReturn(Flux.just(delivery(null)).concatWith(Flux.never()));

        new HangingListener(listener(null), discardNotifier, errorReporter, message -> Mono.never())
                .startListener();

        awaitInFlight(1, "received, neither acked nor nacked");
        verify(channel, after(200).never()).basicAck(anyLong(), anyBoolean());
        assertThat(outcome("ack")).as("the outcomes exist at zero before any happens").isZero();
    }

    @Test
    void aSuccessfulHandlerRecordsExecutionWithSuccessOutcome() throws Exception {
        stubCollaborators(Mono.empty());
        when(receiver.consumeManualAck(anyString(), any(ConsumeOptions.class)))
                .thenReturn(Flux.just(delivery(null)).concatWith(Flux.never()));

        new HangingListener(listener(null), discardNotifier, errorReporter, message -> Mono.empty())
                .startListener();

        verify(channel, timeout(2_000)).basicAck(DELIVERY_TAG, false);
        assertThat(executionCount("success", "test-path")).isEqualTo(1L);
        assertThat(executionCount("error", "test-path")).isZero();
        assertThat(executionCount("timeout", "test-path")).isZero();
    }

    @Test
    void aHandlerThatThrowsInsteadOfReturningAMonoRecordsAnExecutionError() throws Exception {
        stubCollaborators(Mono.empty());
        when(receiver.consumeManualAck(anyString(), any(ConsumeOptions.class)))
                .thenReturn(Flux.just(delivery(null)).concatWith(Flux.never()));

        // e.g. the executor converting a message whose body is not valid JSON, before the handler returns a Mono
        new HangingListener(listener(null), discardNotifier, errorReporter, message -> {
            throw new IllegalArgumentException("the message cannot be converted");
        }).startListener();

        verify(channel, timeout(2_000)).basicNack(DELIVERY_TAG, false, true);
        assertThat(executionCount("error", "test-path")).isEqualTo(1L);
    }

    @Test
    void aRequeuedMessageIsCountedAsRedeliveredWhenItComesBack() throws Exception {
        start(false, -1, delivery(null, true)); // a fast retry: requeued, so the broker sets the redelivered flag

        verify(channel, timeout(2_000)).basicNack(DELIVERY_TAG, false, true);
        assertThat(counter("reactive_commons.consumer.redelivered")).isEqualTo(1.0);
        assertThat(outcome("nack")).isEqualTo(1.0);
    }

    @Test
    void localRetriesThatCanOutlastTheConsumerTimeoutAreReportedAtStartup() {
        // 60 retries x 30 s = 30 minutes without acknowledging the delivery
        assertThat(startupWarnings(false, 60, 30_000, null))
                .singleElement().satisfies(warning -> assertThat(warning)
                        .contains("test-queue", "PT30M plus the handler attempts", "maxRetries 60"));
    }

    @Test
    void theHandlerTimeoutOfEachAttemptCountsTowardsTheConsumerTimeout() {
        // 10 retries x 1 s + 11 attempts x 3 min = 33 minutes 10 seconds
        assertThat(startupWarnings(false, 10, 1_000, Duration.ofMinutes(3)))
                .singleElement().satisfies(warning -> assertThat(warning).contains("PT33M10S", "handlerTimeout PT3M"));
    }

    @Test
    void theGrowingDelaysOfABackoffCountTowardsTheConsumerTimeout() {
        // 40 retries: 1 + 2 + 4 + 8 + 16 + 32 s, then 34 x 60 s = 35 minutes 3 seconds
        assertThat(startupWarnings(new RetryPolicy(false, 40, 1_000, 2, 60_000), null))
                .singleElement().satisfies(warning -> assertThat(warning)
                        .contains("PT35M3S", "retryDelayMultiplier 2.0", "maxRetryDelay PT1M"));
        // the same retries at a fixed delay: 40 s
        assertThat(startupWarnings(false, 40, 1_000, null)).isEmpty();
    }

    @Test
    void shortLocalRetriesAndOtherStrategiesAreNotReported() {
        assertThat(startupWarnings(false, 3, RETRY_DELAY, null)).as("short local retries").isEmpty();
        assertThat(startupWarnings(false, -1, 30_000, null)).as("requeued retries").isEmpty();
        assertThat(startupWarnings(true, 60, 30_000, null)).as("DLQ retries").isEmpty();
    }

    private List<String> startupWarnings(boolean withDLQRetry, long maxRetries, int retryDelay,
                                         Duration handlerTimeout) {
        return startupWarnings(new RetryPolicy(withDLQRetry, maxRetries, retryDelay), handlerTimeout);
    }

    private List<String> startupWarnings(RetryPolicy retryPolicy, Duration handlerTimeout) {
        lenient().when(receiver.consumeManualAck(anyString(), any(ConsumeOptions.class))).thenReturn(Flux.never());
        Logger logger = (Logger) LoggerFactory.getLogger(GenericMessageListener.class);
        ListAppender<ILoggingEvent> logged = new ListAppender<>();
        logged.start();
        logger.addAppender(logged);
        FailingListener listener = new FailingListener(new ReactiveMessageListener(receiver, topologyCreator, 250, 250,
                new SubscriberRegistry(), registry, DOMAIN, handlerTimeout),
                retryPolicy, discardNotifier, errorReporter, handlerCalls);
        try {
            listener.startListener();
        } finally {
            logger.detachAppender(logged);
            listener.stop();
        }
        return logged.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains("consumer_timeout"))
                .toList();
    }

    private void start(boolean withDLQRetry, long maxRetries, AcknowledgableDelivery delivery) {
        start(withDLQRetry, maxRetries, delivery, Mono.empty());
    }

    private void start(boolean withDLQRetry, long maxRetries, AcknowledgableDelivery delivery,
                       Mono<Void> discardNotification) {
        stubCollaborators(discardNotification);
        // one delivery, then the consumer stays subscribed
        when(receiver.consumeManualAck(anyString(), any(ConsumeOptions.class)))
                .thenReturn(Flux.just(delivery).concatWith(Flux.never()));
        new FailingListener(new ReactiveMessageListener(receiver, topologyCreator, 250, 250,
                new SubscriberRegistry(), registry, DOMAIN, null),
                new RetryPolicy(withDLQRetry, maxRetries, RETRY_DELAY), discardNotifier, errorReporter, handlerCalls)
                .startListener();
    }

    private void stubCollaborators(Mono<Void> discardNotification) {
        lenient().when(discardNotifier.tryNotifyDiscard(any(Message.class))).thenReturn(discardNotification);
        lenient().when(errorReporter.reportError(any(Throwable.class), any(Message.class), any(Object.class),
                anyBoolean())).thenReturn(Mono.empty());
    }

    private double counter(String name) {
        return registry.find(name).tags("domain", DOMAIN, "queue", QUEUE).counter().count();
    }

    private double outcome(String outcome) {
        return registry.find("reactive_commons.consumer.messages")
                .tags("domain", DOMAIN, "queue", QUEUE, "outcome", outcome).counter().count();
    }

    private long executionCount(String outcome, String handler) {
        io.micrometer.core.instrument.Timer timer = registry.find("reactive_commons.consumer.handler.execution")
                .tags("domain", DOMAIN, "queue", QUEUE, "outcome", outcome, "handler", handler).timer();
        return timer == null ? 0L : timer.count();
    }

    private ReactiveMessageListener listener(Duration handlerTimeout) {
        return new ReactiveMessageListener(receiver, topologyCreator, 250, 250, new SubscriberRegistry(), registry,
                DOMAIN, handlerTimeout);
    }

    private void awaitInFlight(double expected, String description) {
        await().alias(description).atMost(Duration.ofSeconds(2))
                .until(() -> registry.find("reactive_commons.consumer.in_flight").tags("domain", DOMAIN, "queue", QUEUE)
                        .gauge().value() == expected);
    }

    /**
     * @param deadLetterings the {@code x-death} count of the message, or null when it was never dead-lettered.
     *                       Built with the types the RabbitMQ client decodes AMQP tables and arrays into.
     */
    private AcknowledgableDelivery delivery(Long deadLetterings) {
        return delivery(deadLetterings, false);
    }

    /**
     * @param redelivered the AMQP {@code redelivered} flag the broker sets on a requeued message
     */
    private AcknowledgableDelivery delivery(Long deadLetterings, boolean redelivered) {
        Map<String, Object> headers = new HashMap<>();
        if (deadLetterings != null) {
            HashMap<String, Object> death = new HashMap<>();
            death.put("count", deadLetterings);
            death.put("queue", "test-queue");
            headers.put("x-death", new ArrayList<>(List.of(death)));
        }
        AMQP.BasicProperties properties = new AMQP.BasicProperties.Builder()
                .messageId("message-1")
                .headers(headers)
                .build();
        Delivery delivery = new Delivery(new Envelope(DELIVERY_TAG, redelivered, "exchange", "rk"), properties,
                "{}".getBytes());
        return new AcknowledgableDelivery(delivery, channel, (context, error) -> {
            throw new IllegalStateException(error);
        });
    }

    private static class FailingListener extends GenericMessageListener {
        private final AtomicInteger handlerCalls;

        FailingListener(ReactiveMessageListener listener, RetryPolicy retryPolicy, DiscardNotifier discardNotifier,
                        CustomReporter errorReporter, AtomicInteger handlerCalls) {
            super(new ListenerContext<>(listener, null, null, retryPolicy,
                    false, discardNotifier, errorReporter), "test-queue", "command");
            this.handlerCalls = handlerCalls;
        }

        @Override
        protected Function<Message, Mono<Object>> rawMessageHandler(String executorPath) {
            return message -> Mono.defer(() -> {
                handlerCalls.incrementAndGet();
                return Mono.error(new IllegalStateException("handler failure"));
            });
        }

        @Override
        protected String getExecutorPath(AcknowledgableDelivery msj) {
            return "test-path";
        }

        @Override
        protected Object parseMessageForReporter(Message msj) {
            return new Object();
        }

        @Override
        protected String getKind() {
            return "test";
        }
    }

    private static class HangingListener extends GenericMessageListener {
        private final Function<Message, Mono<Object>> handler;

        HangingListener(ReactiveMessageListener listener, DiscardNotifier discardNotifier,
                        CustomReporter errorReporter, Function<Message, Mono<Object>> handler) {
            this(listener, -1, discardNotifier, errorReporter, handler);
        }

        HangingListener(ReactiveMessageListener listener, long maxRetries, DiscardNotifier discardNotifier,
                        CustomReporter errorReporter, Function<Message, Mono<Object>> handler) {
            this(listener, new RetryPolicy(false, maxRetries, RETRY_DELAY), discardNotifier, errorReporter, handler);
        }

        HangingListener(ReactiveMessageListener listener, RetryPolicy retryPolicy, DiscardNotifier discardNotifier,
                        CustomReporter errorReporter, Function<Message, Mono<Object>> handler) {
            super(new ListenerContext<>(listener, null, null, retryPolicy, false, discardNotifier, errorReporter),
                    QUEUE, "command");
            this.handler = handler;
        }

        @Override
        protected Function<Message, Mono<Object>> rawMessageHandler(String executorPath) {
            return handler;
        }

        @Override
        protected String getExecutorPath(AcknowledgableDelivery msj) {
            return "test-path";
        }

        @Override
        protected Object parseMessageForReporter(Message msj) {
            return new Object();
        }

        @Override
        protected String getKind() {
            return "test";
        }
    }
}

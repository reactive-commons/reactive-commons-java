package org.reactivecommons.async.kafka.listeners;

import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.reactivecommons.async.commons.DiscardNotifier;
import org.reactivecommons.async.commons.ListenerContext;
import org.reactivecommons.async.commons.RetryPolicy;
import org.reactivecommons.async.commons.communications.Message;
import org.reactivecommons.async.commons.exceptions.HandlerTimeoutException;
import org.reactivecommons.async.commons.exceptions.MessageConversionException;
import org.reactivecommons.async.commons.ext.CustomReporter;
import org.reactivecommons.async.kafka.KafkaDlqHeaders;
import org.reactivecommons.async.kafka.communications.ReactiveMessageListener;
import org.reactivecommons.async.kafka.communications.topology.TopologyCreator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.kafka.receiver.ReceiverOffset;
import reactor.kafka.receiver.ReceiverRecord;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SuppressWarnings("unchecked")
@ExtendWith(MockitoExtension.class)
class GenericMessageListenerTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Mock
    private ReactiveMessageListener receiver;
    @Mock
    private TopologyCreator topologyCreator;

    @Test
    void shouldStartListener() {
        // Arrange
        givenAReceivedMessage();
        when(topologyCreator.createTopics(any(List.class))).thenReturn(Mono.empty());
        when(topologyCreator.createDlqTopics(any(List.class))).thenReturn(Mono.empty());
        // Sinks.one() keeps the value even if the handler runs before the StepVerifier subscribes
        Sinks.One<Object> handled = Sinks.one();
        SampleListener sampleListener = listener(true, true, handled);
        // Act
        sampleListener.startListener(topologyCreator);
        // Assert
        StepVerifier.create(handled.asMono()).expectNext("").expectComplete().verify(TIMEOUT);
        verify(topologyCreator, times(1)).createTopics(List.of("topic"));
        verify(topologyCreator, times(1)).createDlqTopics(List.of("topic", "corruptData"));
    }

    @Test
    void shouldNotCreateDlqTopicsWhenDlqIsDisabled() {
        // Arrange
        givenAReceivedMessage();
        when(topologyCreator.createTopics(any(List.class))).thenReturn(Mono.empty());
        Sinks.One<Object> handled = Sinks.one();
        SampleListener sampleListener = listener(false, true, handled);
        // Act
        sampleListener.startListener(topologyCreator);
        // Assert
        StepVerifier.create(handled.asMono()).expectNext("").expectComplete().verify(TIMEOUT);
        verify(topologyCreator, times(1)).createTopics(List.of("topic"));
        verify(topologyCreator, never()).createDlqTopics(any(List.class));
    }

    @Test
    void shouldNotCreateAnyTopicWhenCreateTopologyIsDisabled() {
        // Arrange
        givenAReceivedMessage();
        Sinks.One<Object> handled = Sinks.one();
        SampleListener sampleListener = listener(true, false, handled);
        // Act
        sampleListener.startListener(topologyCreator);
        // Assert
        StepVerifier.create(handled.asMono()).expectNext("").expectComplete().verify(TIMEOUT);
        verify(topologyCreator, never()).createTopics(any(List.class));
        verify(topologyCreator, never()).createDlqTopics(any(List.class));
    }

    @Test
    void shouldRetryAFailedMessageInPlaceUntilItsHandlerSucceeds() {
        // Arrange
        ReceiverOffset offset = givenAReceivedMessage();
        AtomicInteger attempts = new AtomicInteger();
        SampleListener sampleListener = defaultRetryListener(message -> attempts.incrementAndGet() < 3
                ? Mono.error(new IllegalStateException("dependency down"))
                : Mono.empty());
        // Act
        sampleListener.startListener(topologyCreator);
        // Assert
        verify(offset, timeout(TIMEOUT.toMillis())).acknowledge();
        assertThat(attempts).hasValue(3);
        sampleListener.stop();
    }

    @Test
    void shouldNotAcknowledgeAMessageWhileItsHandlerKeepsFailing() {
        // Arrange
        ReceiverOffset offset = givenAReceivedMessage();
        AtomicInteger attempts = new AtomicInteger();
        SampleListener sampleListener = defaultRetryListener(message -> {
            attempts.incrementAndGet();
            return Mono.error(new IllegalStateException("dependency down"));
        });
        // Act
        sampleListener.startListener(topologyCreator);
        // Assert
        await().atMost(TIMEOUT).until(() -> attempts.get() >= 5);
        verify(offset, never()).acknowledge();
        sampleListener.stop();
    }

    @Test
    void shouldSkipAMessageThatCanNeverBeHandledWithoutRetryingIt() {
        // Arrange
        ReceiverOffset offset = givenAReceivedMessage();
        AtomicInteger attempts = new AtomicInteger();
        SampleListener sampleListener = defaultRetryListener(message -> {
            attempts.incrementAndGet();
            return Mono.error(new MessageConversionException("not a valid payload"));
        });
        // Act
        sampleListener.startListener(topologyCreator);
        // Assert
        verify(offset, timeout(TIMEOUT.toMillis())).acknowledge();
        assertThat(attempts).hasValue(1);
        sampleListener.stop();
    }

    @Test
    void shouldAcknowledgeADiscardedMessageOnlyOnceItIsInItsDlq() {
        // Arrange
        ReceiverOffset offset = givenAReceivedMessage();
        DiscardNotifier discardNotifier = mock(DiscardNotifier.class);
        AtomicInteger notifications = new AtomicInteger();
        when(discardNotifier.tryNotifyDiscard(any())).thenReturn(Mono.defer(() -> notifications.incrementAndGet() == 1
                ? Mono.error(new IllegalStateException("broker unreachable"))
                : Mono.empty()));
        SampleListener sampleListener = dlqListener(discardNotifier);
        // Act
        sampleListener.startListener(topologyCreator);
        // Assert
        await().atMost(TIMEOUT).until(() -> notifications.get() >= 1);
        verify(offset, never()).acknowledge();
        verify(offset, timeout(TIMEOUT.toMillis())).acknowledge();
        assertThat(notifications).hasValue(2);
        sampleListener.stop();
    }

    @Test
    void shouldSkipADiscardedMessageTooLargeForItsDlq() {
        // Arrange
        ReceiverOffset offset = givenAReceivedMessage();
        DiscardNotifier discardNotifier = mock(DiscardNotifier.class);
        AtomicInteger notifications = new AtomicInteger();
        when(discardNotifier.tryNotifyDiscard(any())).thenReturn(Mono.defer(() -> {
            notifications.incrementAndGet();
            return Mono.error(new RecordTooLargeException("too large"));
        }));
        SampleListener sampleListener = dlqListener(discardNotifier);
        // Act
        sampleListener.startListener(topologyCreator);
        // Assert
        verify(offset, timeout(TIMEOUT.toMillis())).acknowledge();
        assertThat(notifications).hasValue(1);
        sampleListener.stop();
    }

    @Test
    void shouldSkipATombstoneAndHandleTheNextMessageWithTheSameConsumer() {
        // Arrange: a record without value (a tombstone of a compacted topic) and the one after it
        ReceiverRecord<String, byte[]> tombstone = received("deleted", null, new RecordHeaders());
        ReceiverRecord<String, byte[]> next = received("next", "next".getBytes(StandardCharsets.UTF_8),
                new RecordHeaders());
        givenReceived(tombstone, next);
        List<String> handled = new CopyOnWriteArrayList<>();
        SampleListener sampleListener = defaultRetryListener(message -> {
            handled.add(new String(message.getBody(), StandardCharsets.UTF_8));
            return Mono.empty();
        });
        // Act
        sampleListener.startListener(topologyCreator);
        // Assert: stopped in any case, a listener that lost its flow subscribes again in a loop
        try {
            verify(next.receiverOffset(), timeout(TIMEOUT.toMillis())).acknowledge();
            verify(tombstone.receiverOffset()).acknowledge();
            assertThat(handled).as("messages given to the handler").containsExactly("next");
            verify(receiver, times(1)).listen(anyString(), any(List.class), any());
        } finally {
            sampleListener.stop();
        }
    }

    @Test
    void shouldHandleAMessageWithAHeaderWithoutValueAndTheNextOneWithTheSameConsumer() {
        // Arrange
        ReceiverRecord<String, byte[]> withNullHeader = received("first", "first".getBytes(StandardCharsets.UTF_8),
                new RecordHeaders().add("trace-id", null));
        ReceiverRecord<String, byte[]> next = received("next", "next".getBytes(StandardCharsets.UTF_8),
                new RecordHeaders());
        givenReceived(withNullHeader, next);
        List<String> handled = new CopyOnWriteArrayList<>();
        SampleListener sampleListener = defaultRetryListener(message -> {
            handled.add(new String(message.getBody(), StandardCharsets.UTF_8));
            return Mono.empty();
        });
        // Act
        sampleListener.startListener(topologyCreator);
        // Assert: stopped in any case, a listener that lost its flow subscribes again in a loop
        try {
            verify(next.receiverOffset(), timeout(TIMEOUT.toMillis())).acknowledge();
            verify(withNullHeader.receiverOffset()).acknowledge();
            assertThat(handled).as("messages given to the handler").containsExactly("first", "next");
            verify(receiver, times(1)).listen(anyString(), any(List.class), any());
        } finally {
            sampleListener.stop();
        }
    }

    /**
     * An unacknowledged message is never released by reactor-kafka, which then delays every rebalance of the group
     * by {@code maxDelayRebalance} (60 s): a discarded message must be acknowledged too.
     */
    @Test
    void shouldAcknowledgeAMessageDiscardedAfterItsRetriesWithoutADlq() {
        // Arrange
        ReceiverOffset offset = givenAReceivedMessage();
        AtomicInteger attempts = new AtomicInteger();
        SampleListener sampleListener = new SampleListener(receiver, new ListenerSettings(
                new RetryPolicy(false, 1, 10), mock(DiscardNotifier.class), mock(CustomReporter.class)),
                message -> {
                    attempts.incrementAndGet();
                    return Mono.error(new IllegalStateException("dependency down"));
                });
        // Act
        sampleListener.startListener(topologyCreator);
        // Assert
        verify(offset, timeout(TIMEOUT.toMillis())).acknowledge();
        assertThat(attempts).as("the first attempt and 1 retry").hasValue(2);
        sampleListener.stop();
    }

    /**
     * {@code Schedulers.parallel()} runs the timers of the whole application: a handler, or the discard of a message,
     * must not run there.
     */
    @Test
    void shouldRunEveryRetryAndTheDiscardOnTheThreadsOfTheListener() {
        // Arrange
        ReceiverOffset offset = givenAReceivedMessage();
        List<String> threads = new CopyOnWriteArrayList<>();
        DiscardNotifier discardNotifier = mock(DiscardNotifier.class);
        when(discardNotifier.tryNotifyDiscard(any())).thenReturn(Mono.fromRunnable(() ->
                threads.add("discard:" + Thread.currentThread().getName())));
        SampleListener sampleListener = new SampleListener(receiver, new ListenerSettings(
                new RetryPolicy(true, 2, 10), discardNotifier, mock(CustomReporter.class)), message -> {
            threads.add("attempt:" + Thread.currentThread().getName());
            return Mono.error(new IllegalStateException("dependency down"));
        });
        // Act
        sampleListener.startListener(topologyCreator);
        // Assert
        verify(offset, timeout(TIMEOUT.toMillis())).acknowledge();
        assertThat(threads).as("thread of each attempt and of the discard").hasSize(4)
                .allMatch(thread -> thread.contains(":SampleListener-"));
        sampleListener.stop();
    }

    @Test
    void shouldDiscardTheVeryFailureOfAHandlerWhoseMessageSaysRetriesExhausted() {
        // Arrange
        IllegalStateException failure = new IllegalStateException("Retries exhausted by the payment gateway");
        CustomReporter reporter = reporter();
        AtomicInteger attempts = new AtomicInteger();
        ReceiverOffset offset = givenAReceivedMessage();
        SampleListener sampleListener = new SampleListener(receiver, new ListenerSettings(
                new RetryPolicy(false, 1, 10), mock(DiscardNotifier.class), reporter), message -> {
            attempts.incrementAndGet();
            return Mono.error(failure);
        });
        // Act
        sampleListener.startListener(topologyCreator);
        // Assert
        verify(offset, timeout(TIMEOUT.toMillis())).acknowledge();
        assertThat(reportedFailure(reporter)).isSameAs(failure);
        assertThat(attempts).hasValue(2);
        sampleListener.stop();
    }

    @Test
    void shouldDiscardWithoutRetriesAMessageThatCannotBeReadWhoseFailureSaysRetriesExhausted() {
        // Arrange: not wrapped by the retries, so its own message reaches the classification of the failure
        MessageConversionException failure = new MessageConversionException("Retries exhausted reading the payload");
        CustomReporter reporter = reporter();
        AtomicInteger attempts = new AtomicInteger();
        ReceiverOffset offset = givenAReceivedMessage();
        SampleListener sampleListener = new SampleListener(receiver, new ListenerSettings(
                new RetryPolicy(false, 3, 10), mock(DiscardNotifier.class), reporter), message -> {
            attempts.incrementAndGet();
            return Mono.error(failure);
        });
        // Act
        sampleListener.startListener(topologyCreator);
        // Assert
        verify(offset, timeout(TIMEOUT.toMillis())).acknowledge();
        assertThat(reportedFailure(reporter)).isSameAs(failure);
        assertThat(attempts).as("deliveries to the handler").hasValue(1);
        sampleListener.stop();
    }

    @Test
    void shouldGrowTheDelayBetweenTheRetriesOfAMessageWithABackoff() {
        // Arrange: waits 100 ms, then 300 ms, then 900 ms
        List<Long> attempts = new CopyOnWriteArrayList<>();
        ReceiverOffset offset = givenAReceivedMessage();
        SampleListener sampleListener = new SampleListener(receiver, new ListenerSettings(
                new RetryPolicy(false, 3, 100, 3, 1000), mock(DiscardNotifier.class), reporter()), message -> {
            attempts.add(System.nanoTime());
            return Mono.error(new IllegalStateException("transient failure"));
        });
        // Act
        sampleListener.startListener(topologyCreator);
        // Assert
        verify(offset, timeout(TIMEOUT.toMillis())).acknowledge();
        assertThat(attempts).as("first attempt + 3 retries").hasSize(4);
        assertThat(Duration.ofNanos(attempts.get(1) - attempts.get(0))).isBetween(Duration.ofMillis(100),
                Duration.ofMillis(300));
        assertThat(Duration.ofNanos(attempts.get(2) - attempts.get(1))).isGreaterThanOrEqualTo(Duration.ofMillis(300));
        assertThat(Duration.ofNanos(attempts.get(3) - attempts.get(2))).isGreaterThanOrEqualTo(Duration.ofMillis(900));
        sampleListener.stop();
    }

    /**
     * The discard notifier publishes a new event built from the message: it gets the headers of the DLQ through the
     * subscriber context.
     */
    @Test
    void shouldGiveTheDiscardNotifierWhereTheMessageCameFromAndWhyItWasDiscarded() {
        // Arrange
        ReceiverOffset offset = givenAReceivedMessage();
        AtomicReference<Map<String, Object>> dlqHeaders = new AtomicReference<>();
        DiscardNotifier discardNotifier = mock(DiscardNotifier.class);
        when(discardNotifier.tryNotifyDiscard(any())).thenReturn(Mono.deferContextual(context -> {
            dlqHeaders.set(KafkaDlqHeaders.from(context));
            return Mono.empty();
        }));
        SampleListener sampleListener = dlqListener(discardNotifier);
        // Act
        sampleListener.startListener(topologyCreator);
        // Assert
        verify(offset, timeout(TIMEOUT.toMillis())).acknowledge();
        assertThat(dlqHeaders.get())
                .containsEntry(KafkaDlqHeaders.ORIGINAL_TOPIC, "topic")
                .containsEntry(KafkaDlqHeaders.ORIGINAL_PARTITION, "0")
                .containsEntry(KafkaDlqHeaders.ORIGINAL_OFFSET, "0")
                .containsEntry(KafkaDlqHeaders.EXCEPTION_CLASS, IllegalStateException.class.getName())
                .containsEntry(KafkaDlqHeaders.EXCEPTION_MESSAGE, "dependency down");
        sampleListener.stop();
    }

    /**
     * Closing the application lets the message being handled finish and commits its offset, so it is not delivered
     * again after the restart; the messages behind it are left for the next consumer.
     */
    @Test
    void shouldDrainByWaitingForTheMessageBeingHandledAndCommittingItsOffset() {
        // Arrange
        ReceiverRecord<String, byte[]> first = received("first", "first".getBytes(StandardCharsets.UTF_8),
                new RecordHeaders());
        ReceiverRecord<String, byte[]> second = received("second", "second".getBytes(StandardCharsets.UTF_8),
                new RecordHeaders());
        when(first.receiverOffset().commit()).thenReturn(Mono.empty());
        givenReceived(first, second);
        Sinks.Empty<Void> started = Sinks.empty();
        List<String> handled = new CopyOnWriteArrayList<>();
        SampleListener sampleListener = defaultRetryListener(message -> {
            String body = new String(message.getBody(), StandardCharsets.UTF_8);
            if (body.equals("first")) {
                started.tryEmitEmpty();
                return Mono.delay(Duration.ofMillis(300)).doOnNext(ignored -> handled.add(body)).cast(Object.class);
            }
            handled.add(body);
            return Mono.empty();
        });
        sampleListener.startListener(topologyCreator);
        StepVerifier.create(started.asMono()).expectComplete().verify(TIMEOUT);
        // Act
        StepVerifier.create(sampleListener.drain()).expectComplete().verify(TIMEOUT);
        // Assert
        try {
            assertThat(handled).as("messages handled").containsExactly("first");
            verify(first.receiverOffset()).acknowledge();
            verify(first.receiverOffset()).commit();
            verify(second.receiverOffset(), never()).acknowledge();
        } finally {
            sampleListener.stop();
        }
    }

    @Test
    void shouldDrainWithoutDiscardingAMessageRetriedInPlace() {
        // Arrange
        ReceiverOffset offset = givenAReceivedMessage();
        AtomicInteger attempts = new AtomicInteger();
        SampleListener sampleListener = defaultRetryListener(message -> {
            attempts.incrementAndGet();
            return Mono.error(new IllegalStateException("dependency down"));
        });
        sampleListener.startListener(topologyCreator);
        await().atMost(TIMEOUT).until(() -> attempts.get() >= 2);
        // Act
        StepVerifier.create(sampleListener.drain()).expectComplete().verify(TIMEOUT);
        // Assert: delivered again after the restart, not skipped
        verify(offset, never()).acknowledge();
        sampleListener.stop();
    }

    @ParameterizedTest(name = "maxRetries={0}")
    @ValueSource(longs = {-1, 5})
    void shouldDrainWithoutWaitingOutTheDelayBeforeTheNextRetry(long maxRetries) {
        // Arrange: a backoff whose next wait is a minute
        ReceiverOffset offset = givenAReceivedMessage();
        AtomicInteger attempts = new AtomicInteger();
        SampleListener sampleListener = new SampleListener(receiver, new ListenerSettings(
                new RetryPolicy(false, maxRetries, 60_000, 2, 600_000), mock(DiscardNotifier.class), reporter()),
                message -> {
                    attempts.incrementAndGet();
                    return Mono.error(new IllegalStateException("dependency down"));
                });
        sampleListener.startListener(topologyCreator);
        await().atMost(TIMEOUT).until(() -> attempts.get() >= 1);
        // Act
        StepVerifier.create(sampleListener.drain()).expectComplete().verify(TIMEOUT);
        // Assert: not retried again, and delivered again after the restart, not discarded
        try {
            assertThat(attempts).hasValue(1);
            verify(offset, never()).acknowledge();
        } finally {
            sampleListener.stop();
        }
    }

    @Test
    void shouldFailEachAttemptThatOutlastsTheHandlerTimeout() {
        // Arrange
        KafkaListenerMetrics metrics = givenAHandlerTimeout(Duration.ofMillis(100));
        CustomReporter reporter = reporter();
        AtomicInteger attempts = new AtomicInteger();
        ReceiverOffset offset = givenAReceivedMessage();
        SampleListener sampleListener = new SampleListener(receiver, new ListenerSettings(
                new RetryPolicy(false, 1, 10), mock(DiscardNotifier.class), reporter), message -> {
            attempts.incrementAndGet();
            return Mono.never();
        });
        // Act
        sampleListener.startListener(topologyCreator);
        // Assert: retried once, then discarded
        try {
            verify(offset, timeout(TIMEOUT.toMillis())).acknowledge();
            assertThat(reportedFailure(reporter)).isInstanceOf(HandlerTimeoutException.class);
            assertThat(attempts).as("first attempt + 1 retry").hasValue(2);
            verify(metrics, times(2)).handlerTimedOut("topic");
            verify(metrics, times(2)).handlerFailed("topic");
        } finally {
            sampleListener.stop();
        }
    }

    @Test
    void shouldInterruptAHandlerBlockedPastItsTimeout() {
        // Arrange
        givenAHandlerTimeout(Duration.ofMillis(100));
        AtomicBoolean interrupted = new AtomicBoolean();
        ReceiverOffset offset = givenAReceivedMessage();
        SampleListener sampleListener = new SampleListener(receiver, new ListenerSettings(
                new RetryPolicy(false, 0, 10), mock(DiscardNotifier.class), reporter()),
                message -> Mono.fromCallable(() -> {
                    try {
                        blockFor(TIMEOUT.multipliedBy(2)); // a blocking call without its own timeout
                    } catch (InterruptedException e) {
                        interrupted.set(true);
                        throw e;
                    }
                    return "done";
                }));
        // Act
        sampleListener.startListener(topologyCreator);
        // Assert
        try {
            verify(offset, timeout(TIMEOUT.toMillis())).acknowledge();
            await().atMost(TIMEOUT).untilTrue(interrupted);
        } finally {
            sampleListener.stop();
        }
    }

    /**
     * The timer of the timeout does not wait for a thread of the handlers: with a single one, blocked by the handler
     * itself, the attempt still times out.
     */
    @Test
    void shouldTimeOutAHandlerThatBlocksTheOnlyHandlerThread() {
        // Arrange
        givenAHandlerTimeout(Duration.ofMillis(100));
        KafkaListenerSchedulers schedulers = singleHandlerThread();
        ReceiverOffset offset = givenAReceivedMessage();
        SampleListener sampleListener = new SampleListener(receiver, new ListenerSettings(
                new RetryPolicy(false, 0, 10), mock(DiscardNotifier.class), reporter()), schedulers,
                message -> Mono.fromCallable(() -> {
                    blockFor(TIMEOUT.multipliedBy(2));
                    return "done";
                }));
        // Act
        sampleListener.startListener(topologyCreator);
        // Assert
        try {
            verify(offset, timeout(TIMEOUT.toMillis())).acknowledge();
        } finally {
            sampleListener.stop();
            schedulers.dispose();
        }
    }

    /**
     * The clock of an attempt starts once a thread runs it, not while it waits for one.
     */
    @Test
    void shouldNotCountTheWaitForAHandlerThreadAgainstTheHandlerTimeout() {
        // Arrange: the only thread of the handlers is busy for longer than the timeout
        KafkaListenerMetrics metrics = givenAHandlerTimeout(Duration.ofMillis(200));
        KafkaListenerSchedulers schedulers = singleHandlerThread();
        CountDownLatch busy = new CountDownLatch(1);
        schedulers.handlers().schedule(() -> {
            busy.countDown();
            LockSupport.parkNanos(Duration.ofMillis(500).toNanos());
        });
        AtomicBoolean handled = new AtomicBoolean();
        ReceiverOffset offset = givenAReceivedMessage();
        SampleListener sampleListener = new SampleListener(receiver, new ListenerSettings(
                new RetryPolicy(false, 0, 10), mock(DiscardNotifier.class), reporter()), schedulers,
                message -> Mono.fromCallable(() -> {
                    handled.set(true);
                    return "done";
                }));
        // Act
        await().atMost(TIMEOUT).until(() -> busy.getCount() == 0);
        sampleListener.startListener(topologyCreator);
        // Assert
        try {
            verify(offset, timeout(TIMEOUT.toMillis())).acknowledge();
            assertThat(handled).isTrue();
            verify(metrics, never()).handlerTimedOut(anyString());
        } finally {
            sampleListener.stop();
            schedulers.dispose();
        }
    }

    @Test
    void shouldNotCountATimeoutRaisedByTheHandlerAsAHandlerTimeout() {
        // Arrange
        KafkaListenerMetrics metrics = givenAHandlerTimeout(Duration.ofSeconds(30));
        CustomReporter reporter = reporter();
        TimeoutException failure = new TimeoutException("a downstream call of the handler timed out");
        ReceiverOffset offset = givenAReceivedMessage();
        SampleListener sampleListener = new SampleListener(receiver, new ListenerSettings(
                new RetryPolicy(false, 0, 10), mock(DiscardNotifier.class), reporter),
                message -> Mono.error(failure));
        // Act
        sampleListener.startListener(topologyCreator);
        // Assert
        try {
            verify(offset, timeout(TIMEOUT.toMillis())).acknowledge();
            assertThat(reportedFailure(reporter)).isSameAs(failure);
            verify(metrics).handlerFailed("topic");
            verify(metrics, never()).handlerTimedOut(anyString());
        } finally {
            sampleListener.stop();
        }
    }

    @Test
    void shouldDrainOnceTheHandlerTimeoutCancelsAHungHandler() {
        // Arrange: retried in place until it succeeds, so only the timeout ends the attempt
        givenAHandlerTimeout(Duration.ofMillis(200));
        ReceiverOffset offset = givenAReceivedMessage();
        Sinks.Empty<Void> started = Sinks.empty();
        SampleListener sampleListener = defaultRetryListener(message -> {
            started.tryEmitEmpty();
            return Mono.never();
        });
        sampleListener.startListener(topologyCreator);
        StepVerifier.create(started.asMono()).expectComplete().verify(TIMEOUT);
        // Act
        StepVerifier.create(sampleListener.drain()).expectComplete().verify(TIMEOUT);
        // Assert: left for the next consumer, not discarded
        try {
            verify(offset, never()).acknowledge();
        } finally {
            sampleListener.stop();
        }
    }

    @Test
    void shouldDrainWithoutSkippingAMessageThatCannotBeSentToItsDlqYet() {
        // Arrange
        ReceiverOffset offset = givenAReceivedMessage();
        DiscardNotifier discardNotifier = mock(DiscardNotifier.class);
        AtomicInteger notifications = new AtomicInteger();
        when(discardNotifier.tryNotifyDiscard(any())).thenReturn(Mono.defer(() -> {
            notifications.incrementAndGet();
            return Mono.error(new IllegalStateException("broker unreachable"));
        }));
        SampleListener sampleListener = dlqListener(discardNotifier);
        sampleListener.startListener(topologyCreator);
        await().atMost(TIMEOUT).until(() -> notifications.get() >= 1);
        // Act
        StepVerifier.create(sampleListener.drain()).expectComplete().verify(TIMEOUT);
        // Assert
        verify(offset, never()).acknowledge();
        sampleListener.stop();
    }

    /**
     * The receiver gives the listeners the timeout of their handlers, and records what they report in the metrics
     * returned.
     */
    private KafkaListenerMetrics givenAHandlerTimeout(Duration handlerTimeout) {
        KafkaListenerMetrics metrics = mock(KafkaListenerMetrics.class);
        when(receiver.getHandlerTimeout()).thenReturn(handlerTimeout);
        when(receiver.getMetrics()).thenReturn(metrics);
        return metrics;
    }

    /**
     * Blocks the calling thread for the given time, or until it is interrupted.
     */
    private static void blockFor(Duration time) throws InterruptedException {
        boolean released = new CountDownLatch(1).await(time.toMillis(), TimeUnit.MILLISECONDS);
        assertThat(released).isFalse();
    }

    /**
     * Threads for the listener with a single one for the handlers, to be disposed by the test.
     */
    private static KafkaListenerSchedulers singleHandlerThread() {
        return new KafkaListenerSchedulers(Schedulers.newBoundedElastic(1, 100, "single-handler"),
                Schedulers.newBoundedElastic(1, 100, "single-error-reporter"));
    }

    private static CustomReporter reporter() {
        CustomReporter reporter = mock(CustomReporter.class);
        lenient().when(reporter.reportError(any(Throwable.class), any(), (Object) any(), anyBoolean()))
                .thenReturn(Mono.empty());
        return reporter;
    }

    /**
     * The failure the custom reporter was given when the message was discarded.
     */
    private static Throwable reportedFailure(CustomReporter reporter) {
        ArgumentCaptor<Throwable> failure = ArgumentCaptor.forClass(Throwable.class);
        verify(reporter, timeout(TIMEOUT.toMillis())).reportError(failure.capture(), any(), (Object) any(),
                anyBoolean());
        return failure.getValue();
    }

    private ReceiverRecord<String, byte[]> received(String key, byte[] value, Headers headers) {
        ReceiverRecord<String, byte[]> receiverRecord = mock(ReceiverRecord.class);
        ReceiverOffset offset = mock(ReceiverOffset.class);
        lenient().when(receiverRecord.receiverOffset()).thenReturn(offset);
        lenient().when(receiverRecord.topic()).thenReturn("topic");
        lenient().when(receiverRecord.value()).thenReturn(value);
        lenient().when(receiverRecord.headers()).thenReturn(headers);
        lenient().when(receiverRecord.key()).thenReturn(key);
        return receiverRecord;
    }

    private void givenReceived(ReceiverRecord<String, byte[]>... records) {
        // Never-ending flux, see givenAReceivedMessage()
        Flux<ReceiverRecord<String, byte[]>> flux = Flux.just(records).concatWith(Flux.never());
        when(receiver.listen(anyString(), any(List.class), any())).thenReturn(flux);
    }

    /**
     * A listener with a DLQ, whose handler always fails and is not retried.
     */
    private SampleListener dlqListener(DiscardNotifier discardNotifier) {
        return new SampleListener(receiver, new ListenerSettings(
                new RetryPolicy(true, 0, 10), discardNotifier, mock(CustomReporter.class)),
                message -> Mono.error(new IllegalStateException("dependency down")));
    }

    /**
     * The default retry policy: no DLQ and {@code maxRetries} -1, retrying every 10 ms.
     */
    private SampleListener defaultRetryListener(Function<Message, Mono<Object>> handler) {
        return new SampleListener(receiver, ListenerSettings.defaultRetries(), handler);
    }

    private ReceiverOffset givenAReceivedMessage() {
        ReceiverRecord<String, byte[]> receiverRecord = mock(ReceiverRecord.class);
        ReceiverOffset offset = mock(ReceiverOffset.class);
        lenient().when(receiverRecord.receiverOffset()).thenReturn(offset);
        when(receiverRecord.topic()).thenReturn("topic");
        when(receiverRecord.value()).thenReturn("message".getBytes(StandardCharsets.UTF_8));
        Headers header = new RecordHeaders().add("contentType", "application/json".getBytes(StandardCharsets.UTF_8));
        when(receiverRecord.headers()).thenReturn(header);
        when(receiverRecord.key()).thenReturn("key");
        // Never-ending flux: a completing one would be subscribed again, and the message handled again
        Flux<ReceiverRecord<String, byte[]>> flux = Flux.just(receiverRecord).concatWith(Flux.never());
        when(receiver.listen(anyString(), any(List.class), any())).thenReturn(flux);
        return offset;
    }

    private SampleListener listener(boolean useDLQ, boolean createTopology, Sinks.One<Object> handled) {
        return new SampleListener(
                receiver,
                new ListenerSettings(new RetryPolicy(useDLQ, 1, 1), createTopology, mock(DiscardNotifier.class),
                        mock(CustomReporter.class), Subscription.DEFAULT),
                message -> {
                    handled.tryEmitValue("");
                    return Mono.empty();
                }
        );
    }

    /**
     * The consumer group and the topics a {@link SampleListener} subscribes to.
     */
    public record Subscription(String groupId, List<String> topics) {
        public static final Subscription DEFAULT = new Subscription("appName", List.of("topic"));
    }

    /**
     * How a {@link SampleListener} retries, whether it creates the topology, who it notifies and what it listens to.
     */
    public record ListenerSettings(RetryPolicy retryPolicy, boolean createTopology, DiscardNotifier discardNotifier,
                                   CustomReporter customReporter, Subscription subscription) {

        /**
         * Without creating the topology, on {@link Subscription#DEFAULT}.
         */
        public ListenerSettings(RetryPolicy retryPolicy, DiscardNotifier discardNotifier,
                                CustomReporter customReporter) {
            this(retryPolicy, false, discardNotifier, customReporter, Subscription.DEFAULT);
        }

        /**
         * The default retry policy: no DLQ and {@code maxRetries} -1, retrying every 10 ms, with mocked notifiers.
         */
        public static ListenerSettings defaultRetries() {
            return defaultRetries(mock(DiscardNotifier.class), mock(CustomReporter.class));
        }

        public static ListenerSettings defaultRetries(DiscardNotifier discardNotifier, CustomReporter customReporter) {
            return new ListenerSettings(new RetryPolicy(false, -1, 10), discardNotifier, customReporter);
        }
    }

    /**
     * Listens to {@code event} messages with the given settings and handler.
     */
    public static class SampleListener extends GenericMessageListener {
        private final Function<Message, Mono<Object>> handler;

        public SampleListener(ReactiveMessageListener listener, ListenerSettings settings,
                              Function<Message, Mono<Object>> handler) {
            this(listener, settings, null, handler);
        }

        /**
         * @param schedulers the threads to run on, released by the caller; its own when {@code null}
         */
        public SampleListener(ReactiveMessageListener listener, ListenerSettings settings,
                              KafkaListenerSchedulers schedulers, Function<Message, Mono<Object>> handler) {
            super(new ListenerContext<>(listener, null, null, settings.retryPolicy(), settings.createTopology(),
                            settings.discardNotifier(), settings.customReporter()),
                    "event", settings.subscription().groupId(), settings.subscription().topics(), schedulers);
            this.handler = handler;
        }

        @Override
        protected Function<Message, Mono<Object>> rawMessageHandler(String executorPath) {
            return handler;
        }

        @Override
        protected String getExecutorPath(ReceiverRecord<String, byte[]> msj) {
            return msj.topic();
        }

        @Override
        protected Object parseMessageForReporter(Message msj) {
            return null;
        }
    }
}

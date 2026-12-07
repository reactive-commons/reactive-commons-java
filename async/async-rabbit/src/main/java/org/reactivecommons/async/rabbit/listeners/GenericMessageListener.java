package org.reactivecommons.async.rabbit.listeners;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.ShutdownSignalException;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.reactivecommons.async.commons.ListenerContext;
import org.reactivecommons.async.commons.RetryPolicy;
import org.reactivecommons.async.commons.exceptions.MissingHandlerException;
import org.reactivecommons.async.commons.DiscardNotifier;
import org.reactivecommons.async.commons.FallbackStrategy;
import org.reactivecommons.async.commons.communications.Message;
import org.reactivecommons.async.commons.ext.CustomReporter;
import org.reactivecommons.async.commons.utils.LoggerSubscriber;
import org.reactivecommons.async.rabbit.InstanceIdentifier;
import org.reactivecommons.async.rabbit.RabbitMessage;
import org.reactivecommons.async.rabbit.communications.ReactiveMessageListener;
import org.reactivecommons.async.rabbit.communications.TopologyCreator;
import reactor.core.Disposable;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.rabbitmq.AcknowledgableDelivery;
import reactor.rabbitmq.ConsumeOptions;
import reactor.rabbitmq.Receiver;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static java.lang.String.format;
import static java.util.function.Function.identity;
import static reactor.core.publisher.Mono.defer;

@Slf4j
public abstract class GenericMessageListener {
    public static final int DEFAULT_RETRIES_DLQ = 10;
    /**
     * The handlers are resolved per routing key, which wildcard subscriptions do not bound: only this many are cached,
     * the others are resolved on each message.
     */
    static final int MAX_CACHED_HANDLERS = 1_000;
    /**
     * A delivery waiting this long for a handler thread is reported: the handler pool is shared by every listener
     * and the broker closes the channel of a delivery not acknowledged within its consumer_timeout (30 minutes by
     * default), requeueing every delivery of the channel.
     */
    static final Duration HANDLER_WAIT_WARNING = Duration.ofMinutes(1);
    // the delivery acknowledgement timeout of the broker by default
    static final Duration DEFAULT_CONSUMER_TIMEOUT = Duration.ofMinutes(30);
    private static final long DRAIN_POLL_MILLIS = 20;
    private final ConcurrentHashMap<String, ResolvedHandler> handlers = new ConcurrentHashMap<>();
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private final AtomicLong lastHandlerWaitWarning = new AtomicLong();
    private final Receiver receiver;
    private final ReactiveMessageListener messageListener;
    protected final String queueName;

    private final boolean useDLQRetries;
    private final boolean createTopology;
    private final long maxRetries;
    private final Duration retryDelay;
    private final RetryPolicy retryPolicy;
    private final DiscardNotifier discardNotifier;
    private final String objectType;
    private final CustomReporter customReporter;
    private final ListenerLiveness liveness;
    private final ListenerRestarts restarts;
    protected final ConsumerMetrics metrics;
    private final Duration handlerTimeout;
    private volatile Flux<AcknowledgableDelivery> messageFlux;
    private final AtomicReference<Disposable> activeSubscription = new AtomicReference<>();
    /**
     * The channel the consumer of the current subscription is registered on, to cancel it on shutdown.
     */
    private final AtomicReference<Channel> consumingChannel = new AtomicReference<>();
    /**
     * Whether the maxConcurrency of this listener is counted in the limit of the shared handler pool.
     */
    private final AtomicBoolean handlerPoolRoom = new AtomicBoolean();
    private volatile String consumerTag;

    protected GenericMessageListener(ListenerContext<ReactiveMessageListener> context, String queueName,
                                     String objectType) {
        final ReactiveMessageListener listener = context.listener();
        final RetryPolicy retryPolicy = context.retryPolicy();
        this.receiver = listener.receiver();
        this.queueName = queueName;
        this.messageListener = listener;
        this.createTopology = context.createTopology();
        this.maxRetries = resolveRetries(retryPolicy.withDLQRetry(), retryPolicy.maxRetries());
        this.retryDelay = Duration.ofMillis(retryPolicy.retryDelay());
        this.retryPolicy = retryPolicy;
        this.useDLQRetries = retryPolicy.withDLQRetry();
        this.discardNotifier = context.discardNotifier();
        this.objectType = objectType;
        this.customReporter = context.errorReporter();
        this.liveness = listener.subscriberRegistry() != null
                ? listener.subscriberRegistry().register(queueName)
                : new ListenerLiveness(queueName);
        this.metrics = new ConsumerMetrics(listener.meterRegistry(), listener.domain(), queueName, liveness);
        this.restarts = new ListenerRestarts("listener for queue " + queueName, liveness, metrics, stopped::get,
                this::subscribe);
        this.handlerTimeout = listener.handlerTimeout();
    }

    private static long resolveRetries(boolean useDLQRetries, long maxRetries) {
        return useDLQRetries && maxRetries == -1 ? DEFAULT_RETRIES_DLQ : maxRetries;
    }

    private boolean hasLocalRetries() {
        return !useDLQRetries && maxRetries != -1;
    }

    protected Mono<Void> setUpBindings(TopologyCreator creator) {
        return Mono.empty();
    }

    public void startListener() {
        log.info("Using max concurrency {}, in queue: {}", messageListener.maxConcurrency(), queueName);
        if (useDLQRetries) {
            log.info("ATTENTION! Using DLQ Strategy for retries with {} + 1 Max Retries configured!", maxRetries);
        } else {
            log.info("ATTENTION! Using infinite fast retries as Retry Strategy");
        }
        warnIfLocalRetriesOutlastTheConsumerTimeout();

        final String tag = consumerTag();
        this.consumerTag = tag;
        ConsumeOptions consumeOptions = new ConsumeOptions()
                .qos(messageListener.prefetchCount())
                .consumerTag(tag)
                .exceptionHandler(FailFastAcknowledgmentHandler.INSTANCE)
                // active only once the broker registered the consumer, not when its channel opens
                .consumerRegisteredCallback(liveness::onSubscribed)
                .channelCallback(this::watchChannel);

        // cold: the channel is only opened and the consumer only registered once subscribed (after the bindings)
        final Flux<AcknowledgableDelivery> deliveries = receiver.consumeManualAck(queueName, consumeOptions)
                .doOnError(err -> log.error("Error listening queue {}", getRootCauseMessage(err), err))
                .transform(this::consumeFaultTolerant);
        this.messageFlux = createTopology
                ? setUpBindings(messageListener.topologyCreator()).thenMany(deliveries)
                : deliveries;

        // the shared handler pool grows to fit every listener: one whose handlers block cannot starve the others
        if (handlerPoolRoom.compareAndSet(false, true)) {
            ListenerSchedulers.registerListener(messageListener.maxConcurrency());
        }
        subscribe();
    }

    /**
     * Keeps the channel opened for the consumer, and restarts the listener when the broker closes it.
     */
    private void watchChannel(Channel channel) {
        consumingChannel.set(channel);
        channel.addShutdownListener(cause -> onChannelShutdown(channel, cause));
    }

    private void onChannelShutdown(Channel channel, ShutdownSignalException cause) {
        if (stopped.get()) {
            // the application stopped the listener (e.g. it is shutting down) and closed the channel
            log.debug("Channel of queue {} closed: the listener is stopped", queueName);
            return;
        }
        log.warn("Channel shutdown detected in queue {} channel open: {} connection open: {}",
                queueName, channel.isOpen(), channel.getConnection().isOpen(), cause);
        if (channel.getConnection().isOpen() && !channel.isOpen()) {
            log.warn("Recovering listener for queue: {}", queueName);
            restarts.schedule(ConsumerMetrics.REASON_CHANNEL_SHUTDOWN);
        }
    }

    /**
     * Local retries keep the delivery unacknowledged: beyond the consumer timeout of the broker, it stops waiting for
     * the acknowledgement and requeues the delivery (and, depending on the queue type, every delivery of the channel).
     */
    private void warnIfLocalRetriesOutlastTheConsumerTimeout() {
        if (!hasLocalRetries()) {
            return;
        }
        Duration unacknowledged = retryPolicy.totalRetryDelay(maxRetries);
        if (handlerTimeout != null) {
            unacknowledged = unacknowledged.plus(handlerTimeout.multipliedBy(maxRetries + 1));
        }
        if (unacknowledged.compareTo(DEFAULT_CONSUMER_TIMEOUT) >= 0) {
            final String held = unacknowledged + (handlerTimeout == null ? " plus the handler attempts" : "");
            log.warn("The local retries of queue {} can keep a delivery unacknowledged for {} (maxRetries {}, "
                    + "retryDelay {}, retryDelayMultiplier {}, maxRetryDelay {}, handlerTimeout {}), beyond the "
                    + "default consumer_timeout of the broker ({}): the broker would requeue it. Lower maxRetries, "
                    + "retryDelay or maxRetryDelay, or use withDLQRetry.", queueName, held, maxRetries, retryDelay,
                    retryPolicy.retryDelayMultiplier(), Duration.ofMillis(retryPolicy.maxRetryDelay()),
                    handlerTimeout == null ? "none" : handlerTimeout, DEFAULT_CONSUMER_TIMEOUT);
        }
    }

    private String getRootCauseMessage(Throwable err) {
        Throwable root = err;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage();
    }

    private Flux<AcknowledgableDelivery> consumeFaultTolerant(Flux<AcknowledgableDelivery> messageFlux) {
        return messageFlux.flatMap(msj -> {
            liveness.onDelivery();
            metrics.recordMessageSize(msj.getBody().length);
            if (isRedelivered(msj)) {
                metrics.recordRedelivered();
            }
            final long init = System.nanoTime();
            metrics.recordDeliveryStarted();
            return handle(msj, init)
                    // handle may complete empty (e.g. a query discarded by timeout): acknowledge the delivery itself
                    .doOnSuccess(ignored -> acknowledgeHandled(msj))
                    .onErrorResume(err -> requeueOrAck(msj, err, init))
                    // after the ack/nack (a requeue waits retryDelay first), or cancelled when the listener stops
                    .doFinally(signal -> metrics.recordDeliveryFinished());
        }, messageListener.maxConcurrency());
    }

    /**
     * Acknowledges a message whose handler succeeded. A failed ack (e.g. the socket broke while the connection is lost)
     * is not a failure of the handler: retrying, dead-lettering or discarding the message would treat a processed
     * message as a failed one. It stays unacknowledged, so the broker redelivers it once its channel closes.
     */
    private void acknowledgeHandled(AcknowledgableDelivery msj) {
        try {
            msj.ack();
            metrics.recordOutcome(ConsumerMetrics.OUTCOME_ACK);
        } catch (RuntimeException e) {
            log.warn("Unable to acknowledge message {} of queue {} after its handler succeeded: the broker "
                    + "redelivers it once its channel closes", msj.getProperties().getMessageId(), queueName, e);
        }
    }

    /**
     * Handles a delivery.
     *
     * @param initNanos when the delivery arrived, as a {@link System#nanoTime()}: the durations measured from it do not
     *                  follow the adjustments of the system clock
     */
    protected Mono<AcknowledgableDelivery> handle(AcknowledgableDelivery msj, long initNanos) {
        try {
            final String executorPath = getExecutorPath(msj);
            final ResolvedHandler resolved = getExecutor(executorPath);
            final Function<Message, Mono<Object>> handler = resolved.handler();
            final Message message = RabbitMessage.fromDelivery(msj, executorPath);
            final String handlerTag = resolved.name();

            final AtomicBoolean started = new AtomicBoolean();
            final AtomicLong attemptStart = new AtomicLong();
            Mono<Object> flow = defer(() -> {
                attemptStart.set(System.nanoTime()); // each local retry re-runs the defer: fresh per-attempt timing
                if (started.compareAndSet(false, true)) { // runs on the handler thread; local retries run it again
                    onHandlerStarted(elapsedSince(initNanos));
                }
                return handler.apply(message);
            })
                    // on the defer, not on the handler's Mono: a handler that throws instead of returning a Mono (e.g.
                    // the message cannot be converted) is an error too. A handlerTimeout cancels this upstream, so
                    // neither fires then: the timeout is recorded below
                    .doOnSuccess(ignored -> metrics.recordHandlerExecution(handlerTag,
                            ConsumerMetrics.EXECUTION_SUCCESS, elapsedSince(attemptStart.get())))
                    .doOnError(err -> metrics.recordHandlerExecution(handlerTag,
                            ConsumerMetrics.EXECUTION_ERROR, elapsedSince(attemptStart.get())))
                    .transform(enrichPostProcess(message));
            if (handlerTimeout != null) {
                // a dedicated type, so a TimeoutException thrown by the handler itself is not counted as one
                flow = flow.timeout(handlerTimeout, Mono.error(() -> new HandlerTimeoutException(handlerTimeout)))
                        .doOnError(HandlerTimeoutException.class, err -> metrics.recordHandlerExecution(
                                handlerTag, ConsumerMetrics.EXECUTION_TIMEOUT,
                                elapsedSince(attemptStart.get())));
            }
            flow = flow.subscribeOn(ListenerSchedulers.handlers());
            if (hasLocalRetries()) {
                flow = flow.retryWhen(retryPolicy.retrySpec(maxRetries)
                                .doBeforeRetry(signal -> metrics.recordHandlerRetry()))
                        .onErrorMap(err -> {
                            if (Exceptions.isRetryExhausted(err)) {
                                log.warn(err.getMessage());
                                metrics.recordRetriesExhausted();
                                return err.getCause();
                            }
                            return err;
                        });
            }
            final Timer latency = metrics.handlerLatency();
            if (latency != null) {
                flow = flow.doFinally(signal -> latency.record(elapsedSince(initNanos)));
            }
            return flow.doOnSuccess(o -> logExecution(executorPath, initNanos, true)).thenReturn(msj);
        } catch (Exception e) {
            log.error("ATTENTION !! Outer error protection reached for {}, in Async Consumer!! Severe Warning! ",
                    msj.getProperties().getMessageId());
            return Mono.error(e);
        }
    }

    /**
     * First step of a graceful shutdown: the broker stops delivering to this listener ({@code basic.cancel}), while
     * the deliveries already received keep being handled and acknowledged on their channel. The listener is not
     * restarted anymore. Follow with {@link #awaitInFlight(Duration)} and {@link #stop()}.
     */
    public void stopConsuming() {
        stopped.set(true);
        final Channel channel = consumingChannel.get();
        if (channel == null || !channel.isOpen()) {
            return;
        }
        try {
            channel.basicCancel(consumerTag);
        } catch (Exception e) {
            // not registered (yet) or the channel is closing: stop() closes the channel anyway
            log.debug("Consumer of queue {} not cancelled", queueName, e);
        }
    }

    /**
     * Waits until every delivery received by this listener has been acknowledged (or nacked).
     *
     * @param timeout how long to wait at most
     * @return whether no delivery is in flight anymore
     */
    public boolean awaitInFlight(Duration timeout) {
        final long deadline = System.nanoTime() + timeout.toNanos();
        while (metrics.inFlight() > 0) {
            if (System.nanoTime() - deadline >= 0) {
                log.warn("{} deliveries of queue {} still in flight after {}: the broker redelivers them",
                        metrics.inFlight(), queueName, timeout);
                return false;
            }
            try {
                Thread.sleep(DRAIN_POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    /**
     * Stops consuming from the queue. The current subscription is cancelled and the listener is not restarted.
     */
    public void stop() {
        stopped.set(true);
        final Disposable subscription = activeSubscription.getAndSet(null);
        if (subscription != null) {
            subscription.dispose();
        }
        if (messageListener.subscriberRegistry() != null) {
            messageListener.subscriberRegistry().unregister(queueName);
        }
        if (handlerPoolRoom.compareAndSet(true, false)) {
            ListenerSchedulers.unregisterListener(messageListener.maxConcurrency());
        }
        metrics.close();
    }

    private void subscribe() {
        if (stopped.get()) {
            return;
        }
        // the previous consumer is cancelled before the new one is registered, so they never overlap
        final Disposable previous = activeSubscription.getAndSet(null);
        if (previous != null) {
            previous.dispose();
        }
        final AtomicReference<Throwable> terminationCause = new AtomicReference<>();
        final Disposable subscription = messageFlux
                .doOnError(terminationCause::set)
                .doOnTerminate(() -> {
                    liveness.onTerminated(terminationCause.get());
                    // completed without error: the broker cancelled the consumer (e.g. its queue was deleted)
                    restarts.schedule(terminationCause.get() != null
                            ? ConsumerMetrics.REASON_ERROR : ConsumerMetrics.REASON_CANCEL);
                })
                .subscribeWith(new LoggerSubscriber<>(getClass().getName()));
        final Disposable concurrent = activeSubscription.getAndSet(subscription);
        if (concurrent != null && concurrent != subscription) {
            concurrent.dispose();
        }
        if (stopped.get() && activeSubscription.compareAndSet(subscription, null)) {
            // stop() ran while this subscription was being created
            subscription.dispose();
        }
    }

    private void logExecution(String executorPath, long initNanos, boolean success) {
        try {
            final long timeElapsed = elapsedSince(initNanos).toMillis();
            doLogExecution(executorPath, timeElapsed);
            customReporter.reportMetric(objectType, executorPath, timeElapsed, success);
        } catch (Exception e) {
            log.warn("Unable to send execution metrics!", e);
        }

    }

    private void reportErrorMetric(AcknowledgableDelivery msj, long initNanos) {
        String executorPath;
        try {
            executorPath = getExecutorPath(msj);
        } catch (Exception e) {
            executorPath = "unknown";
        }
        logExecution(executorPath, initNanos, false);
    }

    /**
     * Time elapsed since {@code startNanos}, a {@link System#nanoTime()}: unlike the system clock, it does not jump
     * when the clock is adjusted (e.g. by NTP).
     */
    private static Duration elapsedSince(long startNanos) {
        return Duration.ofNanos(System.nanoTime() - startNanos);
    }

    private void doLogExecution(String executorPath, long timeElapsed) {
        // once per handled message: nothing is built while the level is disabled
        if (log.isDebugEnabled()) {
            log.debug("{} with path {} handled, took {} ms", objectType, executorPath, timeElapsed);
        }
    }

    /**
     * Logs a failed message. Its definitive discard is logged in full: the error with its stack trace at
     * {@code ERROR}, then its headers and the beginning of its body. A retry is logged as a single {@code WARN} line,
     * without stack trace, headers or body, which are logged at {@code DEBUG}: a message that keeps failing is logged
     * again on every retry, and under load writing a stack trace per retry takes the CPU and the log lock the
     * handlers need.
     */
    protected void logError(Throwable err, AcknowledgableDelivery msj, FallbackStrategy strategy) {
        final String messageID = msj.getProperties().getMessageId();
        if (strategy != FallbackStrategy.DEFINITIVE_DISCARD) {
            logRetry(err, msj, messageID, strategy);
            return;
        }
        try {
            log.error("Error encounter while processing message {} of queue {} ({} bytes)", messageID, queueName,
                    msj.getBody().length, err);
            log.warn("Message {} Headers: {} Body: {}", messageID, msj.getProperties().getHeaders(),
                    RabbitMessage.bodyPreview(msj.getBody()));
        } catch (Exception e) {
            log.error("Error Login message Content!!", e);
        } finally {
            log.warn("{}", format(strategy.message, messageID));
        }
    }

    private void logRetry(Throwable err, AcknowledgableDelivery msj, String messageID, FallbackStrategy strategy) {
        if (log.isWarnEnabled()) {
            final String attempt = strategy == FallbackStrategy.RETRY_DLQ
                    ? "retry " + (getRetryNumber(msj) + 1) + " of " + maxRetries
                    : "redelivered " + (msj.getEnvelope() != null && msj.getEnvelope().isRedeliver());
            log.warn("{} - queue {}, {}, failed with {} (stack trace, headers and body at DEBUG)",
                    format(strategy.message, messageID), queueName, attempt, err.toString());
        }
        if (log.isDebugEnabled()) {
            try {
                log.debug("Message {} of queue {} failed. Headers: {} Body: {}", messageID, queueName,
                        msj.getProperties().getHeaders(), RabbitMessage.bodyPreview(msj.getBody()), err);
            } catch (Exception e) {
                log.debug("Error Login message Content!!", e);
            }
        }
    }

    private ResolvedHandler getExecutor(String path) {
        final ResolvedHandler cached = handlers.get(path);
        if (cached != null) {
            return cached;
        }
        final ResolvedHandler resolved = new ResolvedHandler(rawMessageHandler(path), handlerName(path));
        if (handlers.size() < MAX_CACHED_HANDLERS) {
            handlers.putIfAbsent(path, resolved);
        }
        return resolved;
    }

    private void onHandlerStarted(Duration wait) {
        metrics.recordHandlerWait(wait);
        if (wait.compareTo(HANDLER_WAIT_WARNING) < 0) {
            return;
        }
        final long now = System.currentTimeMillis();
        final long last = lastHandlerWaitWarning.get();
        if (now - last >= HANDLER_WAIT_WARNING.toMillis() && lastHandlerWaitWarning.compareAndSet(last, now)) {
            log.warn("A delivery of queue {} waited {} s for a handler thread: the handlers are busy. A delivery "
                    + "not acknowledged within the broker's consumer_timeout gets its channel closed and every "
                    + "delivery of the channel requeued; lower prefetchCount, or set handlerTimeout below "
                    + "consumer_timeout.",
                    queueName, wait.toSeconds());
        }
    }

    protected abstract Function<Message, Mono<Object>> rawMessageHandler(String executorPath);

    /**
     * The name the executions of the handler resolved for this path are tagged with. A listener whose paths are
     * matched by wildcards returns the path its handler was registered with: the code bounds those, while the
     * publishers choose the routing keys a wildcard matches. Null or empty for a handler registered without a path.
     */
    protected String handlerName(String executorPath) {
        return executorPath;
    }

    protected abstract String getExecutorPath(AcknowledgableDelivery msj);

    protected Function<Mono<Object>, Mono<Object>> enrichPostProcess(Message msg) {
        return identity();
    }

    /**
     * Whether retrying a failed message can no longer be of any use, e.g. a query whose caller stopped waiting for
     * its reply. Such a message is discarded instead of retried.
     */
    protected boolean retryIsUseless(AcknowledgableDelivery msj) {
        return false;
    }

    private Mono<AcknowledgableDelivery> requeueOrAck(AcknowledgableDelivery msj, Throwable err, long init) {
        if (err instanceof HandlerTimeoutException) {
            metrics.recordHandlerTimeout();
        }
        final long retryNumber = getRetryNumber(msj);
        final Message rabbitMessage = RabbitMessage.fromDelivery(msj);
        reportErrorMetric(msj, init);
        metrics.recordOutcome(ConsumerMetrics.OUTCOME_HANDLER_ERROR);
        sendErrorToCustomReporter(err, rabbitMessage, isRedelivered(msj));
        // maxRetries == -1 without DLQ means infinite fast retries, never discard (unless retrying cannot help)
        if (err instanceof MissingHandlerException || retryIsUseless(msj)
                || hasLocalRetries() || (maxRetries != -1 && retryNumber >= maxRetries)) { // Discard
            logError(err, msj, FallbackStrategy.DEFINITIVE_DISCARD);
            return discard(msj, rabbitMessage);
        } else if (useDLQRetries) { // DLQ retries
            logError(err, msj, FallbackStrategy.RETRY_DLQ);
            msj.nack(false);
            metrics.recordOutcome(ConsumerMetrics.OUTCOME_DLQ);
            return Mono.just(msj);
        } else { // infinity fast retries
            logError(err, msj, FallbackStrategy.FAST_RETRY);
            return Mono.just(msj).delayElement(retryDelay).doOnNext(m -> {
                m.nack(true);
                metrics.recordOutcome(ConsumerMetrics.OUTCOME_NACK);
            });
        }
    }

    /**
     * Acknowledges a discarded message only once its discard is notified: if the notification cannot be published
     * (e.g. the broker blocks the publishing connection) the message is requeued and discarded again later, instead
     * of being acknowledged and lost.
     */
    private Mono<AcknowledgableDelivery> discard(AcknowledgableDelivery msj, Message rabbitMessage) {
        return discardNotifier.tryNotifyDiscard(rabbitMessage)
                .then(Mono.fromCallable(() -> {
                    msj.ack();
                    metrics.recordOutcome(ConsumerMetrics.OUTCOME_DISCARD);
                    return msj;
                }))
                .onErrorResume(notificationError -> {
                    metrics.recordDiscardNotificationFailed();
                    log.warn("Discard of message {} in queue {} could not be notified: requeued to discard it again",
                            msj.getProperties().getMessageId(), queueName, notificationError);
                    return Mono.just(msj).delayElement(retryDelay).doOnNext(m -> {
                        m.nack(true);
                        metrics.recordOutcome(ConsumerMetrics.OUTCOME_NACK);
                    });
                });
    }

    private void sendErrorToCustomReporter(final Throwable err, final Message message, final boolean redelivered) {
        try {
            customReporter.reportError(err, message, parseMessageForReporter(message), redelivered)
                    .subscribeOn(ListenerSchedulers.errorReporter())
                    .doOnError(t -> log.warn("Error sending error to external reporter", t))
                    .subscribe();
        } catch (Throwable t) {
            log.warn("Error in scheduler when sending error to external reporter", t);
        }
    }

    /**
     * The times the message was dead-lettered, from the {@code count} of the first entry of its {@code x-death}
     * header. Read without assuming its shape: the header may come from another client (e.g. with a 32-bit
     * {@code count}), and a failure here would terminate the whole listener and redeliver the message in a loop.
     */
    private static long getRetryNumber(AcknowledgableDelivery delivery) {
        final AMQP.BasicProperties properties = delivery.getProperties();
        final Map<String, Object> headers = properties != null ? properties.getHeaders() : null;
        if (headers != null && headers.get("x-death") instanceof List<?> deaths && !deaths.isEmpty()
                && deaths.get(0) instanceof Map<?, ?> lastDeath && lastDeath.get("count") instanceof Number count) {
            return count.longValue();
        }
        return 0L;
    }

    /**
     * Whether the message was delivered before: requeued (the AMQP {@code redelivered} flag, e.g. a fast retry or a
     * channel failure) or dead-lettered back from the retry queue ({@code x-death}).
     */
    private boolean isRedelivered(AcknowledgableDelivery delivery) {
        return (delivery.getEnvelope() != null && delivery.getEnvelope().isRedeliver())
                || getRetryNumber(delivery) > 0;
    }

    /**
     * The handler did not complete within the listener's {@code handlerTimeout}. Still a {@link TimeoutException}
     * for the error reporters, but distinguishable from a timeout raised by the handler itself.
     */
    static final class HandlerTimeoutException extends TimeoutException {
        HandlerTimeoutException(Duration handlerTimeout) {
            super("The handler did not complete within the handlerTimeout of " + handlerTimeout);
        }
    }

    protected abstract Object parseMessageForReporter(Message msj);

    protected abstract String getKind();

    /**
     * Consumer tag of this listener. With automatic connection recovery, consumer tags must be unique across all the
     * channels of a connection: the client records the consumers to recover by tag, so listeners sharing a tag on
     * the same connection overwrite each other and only the last one is recovered.
     *
     * @see <a href="https://www.rabbitmq.com/client-libraries/java-api-guide#automatic-recovery-limitations">Failure
     * Detection and Recovery Limitations</a>
     */
    protected String consumerTag() {
        return InstanceIdentifier.getInstanceId(getKind());
    }

    private record ResolvedHandler(Function<Message, Mono<Object>> handler, String name) {
    }
}

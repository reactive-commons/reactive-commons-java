package org.reactivecommons.async.rabbit;

import com.rabbitmq.client.AMQP;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.reactivecommons.api.domain.DomainEventBus;
import org.reactivecommons.async.api.DirectAsyncGateway;
import org.reactivecommons.async.api.handlers.registered.RegisteredQueueListener;
import org.reactivecommons.async.commons.DiscardNotifier;
import org.reactivecommons.async.commons.HandlerResolver;
import org.reactivecommons.async.commons.RetryPolicy;
import org.reactivecommons.async.commons.config.BrokerConfig;
import org.reactivecommons.async.commons.config.IBrokerConfigProps;
import org.reactivecommons.async.commons.ext.CustomReporter;
import org.reactivecommons.async.commons.reply.ReactiveReplyRouter;
import org.reactivecommons.async.rabbit.communications.ReactiveMessageListener;
import org.reactivecommons.async.rabbit.communications.ReactiveMessageSender;
import org.reactivecommons.async.rabbit.communications.TopologyCreator;
import org.reactivecommons.async.rabbit.config.props.AsyncProps;
import org.reactivecommons.async.rabbit.config.props.BrokerConfigProps;
import org.reactivecommons.async.rabbit.converters.json.RabbitJacksonMessageConverter;
import org.reactivecommons.async.rabbit.health.RabbitReactiveHealthIndicator;
import org.reactivecommons.async.starter.broker.BrokerProvider;
import org.reactivecommons.async.starter.config.health.RCHealth;
import org.reactivecommons.async.starter.exceptions.InvalidConfigurationException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.rabbitmq.AcknowledgableDelivery;
import reactor.rabbitmq.BindingSpecification;
import reactor.rabbitmq.ConsumeOptions;
import reactor.rabbitmq.ExchangeSpecification;
import reactor.rabbitmq.QueueSpecification;
import reactor.rabbitmq.Receiver;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.reactivecommons.async.api.HandlerRegistry.DEFAULT_DOMAIN;

@ExtendWith(MockitoExtension.class)
class RabbitMQBrokerProviderTest {
    private final AsyncProps props = new AsyncProps();
    private final BrokerConfig brokerConfig = new BrokerConfig();
    @Mock
    private ReactiveMessageListener listener;
    @Mock
    private TopologyCreator creator;
    @Mock
    private HandlerResolver handlerResolver;
    @Mock
    private RabbitJacksonMessageConverter messageConverter;
    @Mock
    private CustomReporter customReporter;
    @Mock
    private Receiver receiver;
    @Mock
    private ReactiveReplyRouter router;
    @Mock
    private MeterRegistry meterRegistry;
    @Mock
    private ReactiveMessageSender sender;
    @Mock
    private DiscardNotifier discardNotifier;
    @Mock
    private RabbitReactiveHealthIndicator healthIndicator;


    private BrokerProvider<AsyncProps> brokerProvider;


    @BeforeEach
    void init() {
        IBrokerConfigProps configProps = new BrokerConfigProps(props);
        props.setBrokerConfigProps(configProps);
        props.setAppName("test");
        props.setListenReplies(Boolean.TRUE);
        brokerProvider = new RabbitMQBrokerProvider(DEFAULT_DOMAIN, props, brokerConfig,
                new RabbitMQBrokerProvider.Components(router, messageConverter, meterRegistry, customReporter,
                        healthIndicator, listener, sender, discardNotifier, null));
    }

    @Test
    void shouldCreateDomainEventBus() {
        // Act
        DomainEventBus domainBus = brokerProvider.getDomainBus();
        // Assert
        assertThat(domainBus).isExactlyInstanceOf(RabbitDomainEventBus.class);
        // declared through the sender, so the first events wait for the exchange
        verify(sender).declareExchange(any(ExchangeSpecification.class));
    }

    @Test
    void shouldCreateDirectAsyncGateway() {
        when(listener.topologyCreator()).thenReturn(creator);
        when(creator.declare(any(ExchangeSpecification.class)))
                .thenReturn(Mono.empty());
        when(creator.bind(any(BindingSpecification.class)))
                .thenReturn(Mono.empty());
        when(creator.declare(any(QueueSpecification.class)))
                .thenReturn(Mono.just(mock(AMQP.Queue.DeclareOk.class)));
        when(listener.receiver()).thenReturn(receiver);
        when(receiver.consumeAutoAck(any(String.class), any(ConsumeOptions.class))).thenReturn(Flux.never());
        // Act
        DirectAsyncGateway domainBus = brokerProvider.getDirectAsyncGateway();
        brokerProvider.getDirectAsyncGateway();
        // Assert
        assertThat(domainBus).isExactlyInstanceOf(RabbitDirectAsyncGateway.class);
        verify(sender, times(2)).declareExchange(any(ExchangeSpecification.class));
        // a single reply listener, however many times the gateway is requested
        verify(receiver, times(1)).consumeAutoAck(any(String.class), any(ConsumeOptions.class));
    }

    @Test
    void shouldListenDomainEvents() {
        when(listener.topologyCreator()).thenReturn(creator);
        when(creator.declare(any(ExchangeSpecification.class)))
                .thenReturn(Mono.empty());
        when(creator.declareQueue(any(String.class), any())).thenReturn(Mono.just(mock(AMQP.Queue.DeclareOk.class)));
        when(listener.receiver()).thenReturn(receiver);
        when(listener.maxConcurrency()).thenReturn(1);
        when(receiver.consumeManualAck(any(String.class), any())).thenReturn(Flux.never());
        // Act
        brokerProvider.listenDomainEvents(handlerResolver);
        // Assert: registered only, it consumes once the application context is ready
        verify(receiver, never()).consumeManualAck(any(String.class), any());
        brokerProvider.start();
        verify(receiver, times(1)).consumeManualAck(any(String.class), any());
    }

    @Test
    void aListenerRegisteredOnceTheProviderStartedConsumesRightAway() {
        when(listener.topologyCreator()).thenReturn(creator);
        when(creator.declare(any(ExchangeSpecification.class)))
                .thenReturn(Mono.empty());
        when(creator.declareQueue(any(String.class), any())).thenReturn(Mono.just(mock(AMQP.Queue.DeclareOk.class)));
        when(listener.receiver()).thenReturn(receiver);
        when(listener.maxConcurrency()).thenReturn(1);
        when(receiver.consumeManualAck(any(String.class), any())).thenReturn(Flux.never());
        brokerProvider.start();
        // Act
        brokerProvider.listenDomainEvents(handlerResolver);
        // Assert
        verify(receiver, times(1)).consumeManualAck(any(String.class), any());
        brokerProvider.start(); // started once
        verify(receiver, times(1)).consumeManualAck(any(String.class), any());
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void shouldListenNotificationEvents() {
        when(handlerResolver.hasNotificationListeners()).thenReturn(true);
        when(listener.topologyCreator()).thenReturn(creator);
        when(creator.declare(any(ExchangeSpecification.class)))
                .thenReturn(Mono.empty());
        when(creator.declare(any(QueueSpecification.class)))
                .thenReturn(Mono.just(mock(AMQP.Queue.DeclareOk.class)));
        when(listener.receiver()).thenReturn(receiver);
        when(listener.maxConcurrency()).thenReturn(1);
        when(receiver.consumeManualAck(any(String.class), any())).thenReturn(Flux.never());
        List mockedListeners = spy(List.of());
        when(handlerResolver.getNotificationListeners()).thenReturn(mockedListeners);
        // Act
        brokerProvider.listenNotificationEvents(handlerResolver);
        brokerProvider.start();
        // Assert
        verify(receiver, times(1)).consumeManualAck(any(String.class), any());
    }

    @Test
    void shouldListenCommands() {
        when(handlerResolver.hasCommandHandlers()).thenReturn(true);
        when(listener.topologyCreator()).thenReturn(creator);
        when(creator.declare(any(ExchangeSpecification.class)))
                .thenReturn(Mono.empty());
        when(creator.declareQueue(any(String.class), any()))
                .thenReturn(Mono.just(mock(AMQP.Queue.DeclareOk.class)));
        when(creator.bind(any(BindingSpecification.class)))
                .thenReturn(Mono.empty());
        when(listener.receiver()).thenReturn(receiver);
        when(listener.maxConcurrency()).thenReturn(1);
        when(receiver.consumeManualAck(any(String.class), any())).thenReturn(Flux.never());
        // Act
        brokerProvider.listenCommands(handlerResolver);
        brokerProvider.start();
        // Assert
        verify(receiver, times(1)).consumeManualAck(any(String.class), any());
    }

    @Test
    void shouldListenQueries() {
        when(handlerResolver.hasQueryHandlers()).thenReturn(true);
        when(listener.topologyCreator()).thenReturn(creator);
        when(creator.declare(any(ExchangeSpecification.class)))
                .thenReturn(Mono.empty());
        when(creator.declareQueue(any(String.class), any()))
                .thenReturn(Mono.just(mock(AMQP.Queue.DeclareOk.class)));
        when(creator.bind(any(BindingSpecification.class)))
                .thenReturn(Mono.empty());
        when(listener.receiver()).thenReturn(receiver);
        when(listener.maxConcurrency()).thenReturn(1);
        when(receiver.consumeManualAck(any(String.class), any())).thenReturn(Flux.never());
        // Act
        brokerProvider.listenQueries(handlerResolver);
        brokerProvider.start();
        // Assert
        verify(receiver, times(1)).consumeManualAck(any(String.class), any());
    }

    @Test
    void shouldListenQueuesWithSingleQueue() {
        RegisteredQueueListener queueListener = mock(RegisteredQueueListener.class);
        when(queueListener.queueName()).thenReturn("test.queue");
        when(queueListener.topologyHandlerSetup()).thenReturn(topologyCreator -> Mono.empty());

        when(listener.topologyCreator()).thenReturn(creator);
        when(listener.receiver()).thenReturn(receiver);
        when(listener.maxConcurrency()).thenReturn(1);
        when(receiver.consumeManualAck(any(String.class), any())).thenReturn(Flux.never());
        when(handlerResolver.getQueueListeners()).thenReturn(Map.of("test.queue", queueListener));

        brokerProvider.listenQueues(handlerResolver);
        brokerProvider.start();

        verify(receiver, times(1)).consumeManualAck(any(String.class), any());
    }

    @Test
    void shouldListenQueuesWithMultipleQueues() {
        RegisteredQueueListener queueListener1 = mock(RegisteredQueueListener.class);
        RegisteredQueueListener queueListener2 = mock(RegisteredQueueListener.class);
        RegisteredQueueListener queueListener3 = mock(RegisteredQueueListener.class);

        when(queueListener1.queueName()).thenReturn("test.queue1");
        when(queueListener1.topologyHandlerSetup()).thenReturn(topologyCreator -> Mono.empty());
        when(queueListener2.queueName()).thenReturn("test.queue2");
        when(queueListener2.topologyHandlerSetup()).thenReturn(topologyCreator -> Mono.empty());
        when(queueListener3.queueName()).thenReturn("test.queue3");
        when(queueListener3.topologyHandlerSetup()).thenReturn(topologyCreator -> Mono.empty());

        when(listener.topologyCreator()).thenReturn(creator);
        when(listener.receiver()).thenReturn(receiver);
        when(listener.maxConcurrency()).thenReturn(1);
        when(receiver.consumeManualAck(any(String.class), any())).thenReturn(Flux.never());
        when(handlerResolver.getQueueListeners()).thenReturn(
                Map.of(
                        "test.queue1", queueListener1,
                        "test.queue2", queueListener2,
                        "test.queue3", queueListener3
                )
        );

        brokerProvider.listenQueues(handlerResolver);
        brokerProvider.start();

        verify(receiver, times(3)).consumeManualAck(any(String.class), any());
    }

    @Test
    void shouldNotListenQueuesWhenNoQueuesRegistered() {
        when(handlerResolver.getQueueListeners()).thenReturn(java.util.Map.of());

        brokerProvider.listenQueues(handlerResolver);

        verify(receiver, times(0)).consumeManualAck(any(String.class), any());
    }

    @Test
    void shouldNotListenTopicsBecauseRabbitMQHasNoTopicConcept() {
        brokerProvider.listenTopics(handlerResolver);

        verify(handlerResolver, times(0)).getTopicListeners();
        verify(receiver, times(0)).consumeManualAck(any(String.class), any());
    }

    @Test
    void shouldStopConsumingAndCloseTheReceiverAndSenderOnClose() {
        AtomicBoolean cancelled = new AtomicBoolean();
        when(handlerResolver.hasCommandHandlers()).thenReturn(true);
        when(listener.topologyCreator()).thenReturn(creator);
        when(creator.declare(any(ExchangeSpecification.class))).thenReturn(Mono.empty());
        when(creator.declareQueue(any(String.class), any()))
                .thenReturn(Mono.just(mock(AMQP.Queue.DeclareOk.class)));
        when(creator.bind(any(BindingSpecification.class))).thenReturn(Mono.empty());
        when(listener.receiver()).thenReturn(receiver);
        when(listener.maxConcurrency()).thenReturn(1);
        when(receiver.consumeManualAck(any(String.class), any()))
                .thenReturn(Flux.<AcknowledgableDelivery>never().doOnCancel(() -> cancelled.set(true)));

        brokerProvider.listenCommands(handlerResolver);
        brokerProvider.start();
        brokerProvider.close();

        assertThat(cancelled).isTrue();
        verify(receiver).close();
        verify(sender).close();
    }

    @Test
    void shouldProxyHealthCheck() {
        when(healthIndicator.health()).thenReturn(Mono.fromSupplier(() -> RCHealth.builder().up().build()));
        // Act
        Mono<RCHealth> flow = brokerProvider.healthCheck();
        // Assert
        StepVerifier.create(flow)
                .expectNextMatches(health -> health.status().equals(RCHealth.Status.UP))
                .verifyComplete();
    }

    @Test
    void shouldRetryAtAFixedDelayByDefault() {
        AsyncProps domainProps = AsyncProps.builder().maxRetries(3).retryDelay(500).build();

        assertThat(RabbitMQBrokerProvider.retryPolicy("accounts", domainProps))
                .isEqualTo(new RetryPolicy(false, 3, 500));
    }

    @Test
    void shouldGrowTheDelayOfTheLocalRetries() {
        AsyncProps domainProps = AsyncProps.builder().maxRetries(3).retryDelay(500).retryDelayMultiplier(2.0)
                .maxRetryDelay(8000).build();

        assertThat(RabbitMQBrokerProvider.retryPolicy("accounts", domainProps))
                .isEqualTo(new RetryPolicy(false, 3, 500, 2.0, 8000));
    }

    @ParameterizedTest(name = "withDLQRetry={0}, maxRetries={1}")
    @CsvSource({"true, 3", "true, -1", "false, -1"})
    void shouldRejectABackoffOfRetriesOtherThanTheLocalOnes(boolean withDLQRetry, int maxRetries) {
        AsyncProps domainProps = AsyncProps.builder().withDLQRetry(withDLQRetry).maxRetries(maxRetries)
                .retryDelayMultiplier(2.0).maxRetryDelay(8000).build();

        assertThatThrownBy(() -> RabbitMQBrokerProvider.retryPolicy("accounts", domainProps))
                .isInstanceOf(InvalidConfigurationException.class)
                .hasMessageContaining("accounts").hasMessageContaining("only applies to local retries");
    }

    @Test
    void shouldFailToCreateTheProviderOfADomainWithAnInvalidBackoff() {
        props.setMaxRetries(3);
        props.setRetryDelayMultiplier(2.0);
        RabbitMQBrokerProvider.Components components = new RabbitMQBrokerProvider.Components(router,
                messageConverter, meterRegistry, customReporter, healthIndicator, listener, sender, discardNotifier,
                null);

        assertThatThrownBy(() -> new RabbitMQBrokerProvider(DEFAULT_DOMAIN, props, brokerConfig, components))
                .isInstanceOf(InvalidConfigurationException.class)
                .hasMessageContaining("maxRetryDelay");
    }
}

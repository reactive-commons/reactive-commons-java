package org.reactivecommons.test;

import lombok.extern.slf4j.Slf4j;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.reactivecommons.api.domain.Command;
import org.reactivecommons.async.api.DirectAsyncGateway;
import org.reactivecommons.async.api.HandlerRegistry;
import org.reactivecommons.async.impl.config.annotations.EnableDirectAsyncGateway;
import org.reactivecommons.async.impl.config.annotations.EnableMessageListeners;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;

import static reactor.core.publisher.Flux.range;

@Slf4j
@SpringBootTest
class CommandsProcessPerfTest {

    private static final String COMMAND_NAME = "app.command.test";
    private static final int MESSAGE_COUNT = 40000;
    private static final Semaphore semaphore = new Semaphore(0);
    private static final CountDownLatch latch = new CountDownLatch(12 + 1);

    @Autowired
    private DirectAsyncGateway gateway;

    @Value("${spring.application.name}")
    private String appName;


    @Test
    void commandShouldArrive() throws InterruptedException {
        final long init_p = System.currentTimeMillis();
        createMessages(MESSAGE_COUNT);
        final long end_p = System.currentTimeMillis() - init_p;
        log.info("Total Publication Time: {}ms", end_p);

        latch.countDown();
        final long init = System.currentTimeMillis();
        semaphore.acquire(MESSAGE_COUNT);
        final long end = System.currentTimeMillis();

        final long total = end - init;
        final double microsPerMessage = ((total + 0.0) / MESSAGE_COUNT) * 1000;
        log.info("Message count: {}", MESSAGE_COUNT);
        log.info("Total Execution Time: {}ms", total);
        log.info("Microseconds per message: {}us", microsPerMessage);
        if (System.getProperty("env.ci") == null) {
            Assertions.assertThat(microsPerMessage).isLessThan(140);
        }
    }


    private void createMessages(int count) throws InterruptedException {
        Flux.range(0, count).flatMap(value -> {
            Command<DummyMessage> command = new Command<>("app.command.test", UUID.randomUUID().toString(), new DummyMessage());
            return gateway.sendCommand(command, appName).doOnSuccess(_v -> semaphore.release()).thenReturn(value);
        }).subscribe();

        log.info("Wait for publish");
        semaphore.acquire(count);
    }


    @SpringBootApplication
    @EnableDirectAsyncGateway
    @EnableMessageListeners
    static class App {
        public static void main(String[] args) {
            SpringApplication.run(App.class, args);
        }

        @Bean
        public HandlerRegistry registry() {
            final HandlerRegistry registry = range(0, 20)
                    .reduce(HandlerRegistry.register(), (r, i) ->
                            r.handleCommand("app.command.name" + i, message -> Mono.empty(), Map.class))
                    .block();
            return registry
                    .handleCommand(COMMAND_NAME, this::handleSimple, DummyMessage.class);
        }

        private Mono<Void> handleSimple(Command<DummyMessage> message) {
            return Mono.fromRunnable(() -> {
                if (latch.getCount() > 0) {
                    latch.countDown();
                    try {
                        latch.await();
                    } catch (InterruptedException e) {
                        e.printStackTrace();
                    }
                }
                semaphore.release();
            });
        }

    }
}

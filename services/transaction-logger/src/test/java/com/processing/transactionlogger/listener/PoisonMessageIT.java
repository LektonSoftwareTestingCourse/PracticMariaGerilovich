package com.processing.transactionlogger.listener;

import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.common.dto.transactionlogger.TransactionStatus;
import com.processing.transactionlogger.config.RabbitMQConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PoisonMessageIT.DeadLetterTopology.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PoisonMessageIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    @ServiceConnection
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:3.13-management-alpine");

    @Autowired
    private RabbitTemplate rabbit;
    @Autowired
    private RabbitListenerEndpointRegistry listeners;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private TestRestTemplate http;

    private RabbitAdmin admin;

    @BeforeEach
    void cleanDatabaseAndQueues() {
        admin = new RabbitAdmin(rabbit.getConnectionFactory());
        listeners.stop();
        admin.purgeQueue(RabbitMQConfig.QUEUE, false);
        admin.purgeQueue(RabbitMQConfig.DLQ_QUEUE, false);
        jdbc.execute("TRUNCATE transactions RESTART IDENTITY CASCADE");
        listeners.start();
        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() -> {
            assertThat(admin.getQueueInfo(RabbitMQConfig.DLQ_QUEUE)).isNotNull();
            assertThat(admin.getQueueInfo(RabbitMQConfig.QUEUE)).isNotNull().satisfies(info ->
                    assertThat(info.getConsumerCount()).isPositive());
        });
    }

    @Test
    void shouldRejectMalformedJsonOnceAndContinueProcessingValidMessages() {
        String poisonId = UUID.randomUUID().toString();
        byte[] poisonBody = ("{\"broken-" + poisonId).getBytes(StandardCharsets.UTF_8);
        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setMessageId(poisonId);

        rabbit.send(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, new Message(poisonBody, properties));

        AtomicReference<Message> deadLetter = new AtomicReference<>();
        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() -> {
            if (deadLetter.get() == null) {
                deadLetter.set(rabbit.receive(RabbitMQConfig.DLQ_QUEUE));
            }
            assertThat(deadLetter.get()).isNotNull();
        });
        Message rejected = deadLetter.get();
        assertThat(rejected.getBody()).isEqualTo(poisonBody);
        assertThat(rejected.getMessageProperties().getMessageId()).isEqualTo(poisonId);
        List<?> deaths = (List<?>) rejected.getMessageProperties().getHeaders().get("x-death");
        assertThat(deaths).hasSize(1);
        Map<?, ?> death = (Map<?, ?>) deaths.getFirst();
        assertThat(death.get("queue").toString()).isEqualTo(RabbitMQConfig.QUEUE);
        assertThat(death.get("reason").toString()).isEqualTo("rejected");
        assertThat(((Number) death.get("count")).longValue()).isEqualTo(1L);
        assertThat(admin.getQueueInfo(RabbitMQConfig.QUEUE).getMessageCount()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM transactions", Long.class)).isZero();

        TransactionRequest valid = validTransaction();
        rabbit.convertAndSend(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, valid);

        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() -> {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM transactions WHERE id = ? AND rrn = ?",
                    Long.class, valid.id(), valid.rrn())).isEqualTo(1L);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM transactions", Long.class)).isEqualTo(1L);
            assertThat(admin.getQueueInfo(RabbitMQConfig.QUEUE).getMessageCount()).isZero();
            assertThat(admin.getQueueInfo(RabbitMQConfig.DLQ_QUEUE).getMessageCount()).isZero();
        });
        assertThat(http.getForEntity("/actuator/health", String.class).getStatusCode().value()).isEqualTo(200);
    }

    private static TransactionRequest validTransaction() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        String pan = "400000" + random.nextLong(1_000_000_000L, 10_000_000_000L);
        String stan = Long.toString(random.nextLong(100_000, 1_000_000));
        String rrn = Long.toString(random.nextLong(100_000_000_000L, 1_000_000_000_000L));
        return new TransactionRequest(UUID.randomUUID(), "0100", stan, rrn, pan, "000000", new BigDecimal("100"),
                "643", "TERM0001", "POS", "MERCHANT0000001", "5411", "ACQ001", "ISS001", BigDecimal.ONE,
                TransactionStatus.APPROVED, null, "123456", 1, Instant.now(), Instant.now());
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class DeadLetterTopology {
        @Bean
        DirectExchange testTransactionDlx() {
            return new DirectExchange(RabbitMQConfig.DLX_EXCHANGE, true, false);
        }

        @Bean
        Queue testTransactionDlq() {
            return QueueBuilder.durable(RabbitMQConfig.DLQ_QUEUE).ttl(60_000).build();
        }

        @Bean
        Binding testTransactionDlqBinding(DirectExchange testTransactionDlx, Queue testTransactionDlq) {
            return BindingBuilder.bind(testTransactionDlq).to(testTransactionDlx).with(RabbitMQConfig.DLQ_ROUTING_KEY);
        }
    }
}

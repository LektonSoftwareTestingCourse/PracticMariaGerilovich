package com.processing.transactionlogger.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.extension.TestWatcher;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
class AuthorizationChainIT {

    private static final Network NETWORK = Network.newNetwork();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withNetwork(NETWORK).withNetworkAliases("postgres");

    @Container
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:3.13-management-alpine")
            .withEnv("RABBITMQ_DEFAULT_USER", "smp").withEnv("RABBITMQ_DEFAULT_PASS", "smp")
            .withNetwork(NETWORK).withNetworkAliases("rabbit");

    @Container
    static final GenericContainer<?> WIREMOCK = new GenericContainer<>("wiremock/wiremock:3.9.1")
            .withNetwork(NETWORK).withNetworkAliases("wiremock").withExposedPorts(8080)
            .waitingFor(Wait.forHttp("/__admin/mappings").forStatusCode(200));

    @Container
    static final GenericContainer<?> CARDS = service("card-management", "cards")
            .withEnv("METRICS_SCHEDULER_ENABLED", "false").dependsOn(POSTGRES, RABBIT);

    @Container
    static final GenericContainer<?> AUTHORIZATION = service("authorization", "authorization")
            .withEnv("CARD_MGMT_URL", "http://cards:8080")
            .withEnv("BIN_LOOKUP_URL", "http://wiremock:8080").dependsOn(CARDS, WIREMOCK);

    @Container
    static final GenericContainer<?> LOGGER = service("transaction-logger", "logger")
            .withEnv("SPRING_AMQP_DESERIALIZATION_TRUST_ALL", "true").dependsOn(POSTGRES, RABBIT);

    @Container
    static final GenericContainer<?> SWITCH = service("switch", "switch")
            .withEnv("AUTH_URL", "http://authorization:8080")
            .withEnv("LOGGER_URL", "http://logger:8080")
            .withEnv("MERCHANT_URL", "http://wiremock:8080").dependsOn(AUTHORIZATION, LOGGER, WIREMOCK);

    @RegisterExtension
    static final TestWatcher FAILURE_LOGS = new TestWatcher() {
        @Override
        public void testFailed(ExtensionContext context, Throwable cause) {
            for (GenericContainer<?> container : new GenericContainer<?>[]{CARDS, AUTHORIZATION, LOGGER, SWITCH}) {
                System.err.println("Container " + container.getNetworkAliases() + ":\n" + container.getLogs());
            }
        }
    };

    private static CachingConnectionFactory rabbitConnection;
    private JdbcTemplate jdbc;
    private RabbitAdmin admin;

    @BeforeEach
    void cleanDatabaseAndQueuesAndConfigureStubs() throws Exception {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword()));
        if (rabbitConnection == null) {
            rabbitConnection = new CachingConnectionFactory(RABBIT.getHost(), RABBIT.getAmqpPort());
            rabbitConnection.setUsername("smp");
            rabbitConnection.setPassword("smp");
        }
        admin = new RabbitAdmin(rabbitConnection);
        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() -> {
            assertThat(admin.getQueueInfo("transaction-log")).isNotNull().satisfies(info ->
                    assertThat(info.getConsumerCount()).isPositive());
            assertThat(admin.getQueueInfo("transaction-log-dlq")).isNotNull();
        });
        admin.purgeQueue("transaction-log", false);
        admin.purgeQueue("transaction-log-dlq", false);
        admin.purgeQueue("card-notifications", false);
        admin.purgeQueue("card-notifications-dlq", false);
        jdbc.execute("TRUNCATE transactions, limit_usage, cards, reservations, reservation_rollbacks, outbox_event "
                + "RESTART IDENTITY CASCADE");
        assertThat(send(WIREMOCK, "/__admin/reset", "POST", "{}").statusCode()).isEqualTo(200);
        stub("GET", "/api/bin/400000", Map.of("bin", "400000", "issuerId", "ISS001",
                "issuerName", "Integration Test Bank"));
        stub("POST", "/api/simulator/merchant/fee", Map.of("acquirerFee", 25));
    }

    @Test
    void shouldApproveAndCommitLimitsReservationAndAsynchronousLog() throws Exception {
        String cardRequest = """
                {"bin":"400000","cardholderName":"MARIA GERILOVICH","currencyCode":"643",
                 "dailyLimit":10000,"monthlyLimit":100000,"initialBalance":50000}
                """;
        HttpResponse<String> created = send(CARDS, "/api/cards", "POST", cardRequest);
        assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
        String pan = JSON.readTree(created.body()).path("pan").asText();
        assertThat(pan).matches("400000\\d{10}");
        String stan = Long.toString(ThreadLocalRandom.current().nextLong(100_000, 1_000_000));
        String request = """
                {"mti":"0100","stan":"%s","pan":"%s","processingCode":"000000","amount":1000,
                 "currencyCode":"643","transmissionDateTime":"2026-06-15T12:00:00Z","terminalId":"TERM0001",
                 "terminalType":"POS","merchantId":"MERCHANT0000001","mcc":"5411","acquirerId":"ACQ001"}
                """.formatted(stan, pan);

        HttpResponse<String> response = send(SWITCH, "/api/internal/route", "POST", request);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode approved = JSON.readTree(response.body());
        assertThat(approved.path("status").asText()).isEqualTo("APPROVED");
        assertThat(approved.path("responseCode").asText()).isEqualTo("00");
        assertThat(approved.path("stan").asText()).isEqualTo(stan);
        String rrn = approved.path("rrn").asText();
        assertThat(rrn).matches("\\d{12}");

        Map<String, Object> usage = jdbc.queryForMap("SELECT daily_amount, monthly_amount FROM limit_usage "
                + "WHERE pan = ? AND usage_date = DATE '2026-06-15'", pan);
        assertThat((BigDecimal) usage.get("daily_amount")).isEqualByComparingTo("1000");
        assertThat((BigDecimal) usage.get("monthly_amount")).isEqualByComparingTo("1000");
        Map<String, Object> reservation = jdbc.queryForMap(
                "SELECT reservation_amount, status FROM reservations WHERE pan = ? AND rrn = ?", pan, rrn);
        assertThat((BigDecimal) reservation.get("reservation_amount")).isEqualByComparingTo("1000");
        assertThat(reservation.get("status")).isEqualTo("RESERVED");
        assertThat(jdbc.queryForObject("SELECT available_balance FROM cards WHERE pan = ?", BigDecimal.class, pan))
                .isEqualByComparingTo("49000");

        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() -> {
            var rows = jdbc.queryForList(
                    "SELECT pan, stan, amount, status, acquiring_fee FROM transactions WHERE rrn = ?", rrn);
            assertThat(rows).hasSize(1);
            Map<String, Object> logged = rows.getFirst();
            assertThat(logged.get("pan")).isEqualTo(pan);
            assertThat(logged.get("stan")).isEqualTo(stan);
            assertThat(logged.get("status")).isEqualTo("APPROVED");
            assertThat((BigDecimal) logged.get("amount")).isEqualByComparingTo("1000");
            assertThat((BigDecimal) logged.get("acquiring_fee")).isEqualByComparingTo("25");
            assertThat(admin.getQueueInfo("transaction-log").getMessageCount()).isZero();
            assertThat(admin.getQueueInfo("transaction-log-dlq").getMessageCount()).isZero();
        });
        verifyStubCalledOnce("GET", "/api/bin/400000");
        verifyStubCalledOnce("POST", "/api/simulator/merchant/fee");
        assertThat(JSON.readTree(send(WIREMOCK, "/__admin/requests/unmatched", "GET", null).body())
                .path("requests").size()).isZero();
    }

    private static GenericContainer<?> service(String artifact, String alias) {
        Path jar = Path.of(System.getProperty("services.directory"), artifact, "target", artifact + "-1.0.0.jar")
                .toAbsolutePath().normalize();
        if (!Files.isRegularFile(jar)) {
            throw new IllegalStateException("Build the entire reactor: mvn -f services/pom.xml -Pintegration-tests verify: "
                    + jar);
        }
        return new GenericContainer<>("eclipse-temurin:21-jre-alpine")
                .withNetwork(NETWORK).withNetworkAliases(alias).withExposedPorts(8080)
                .withCopyFileToContainer(MountableFile.forHostPath(jar), "/app.jar")
                .withCommand("java", "-jar", "/app.jar", "--server.port=8080")
                .withEnv("POSTGRES_HOST", "postgres").withEnv("POSTGRES_PORT", "5432")
                .withEnv("POSTGRES_DB", POSTGRES.getDatabaseName())
                .withEnv("POSTGRES_USER", POSTGRES.getUsername()).withEnv("POSTGRES_PASSWORD", POSTGRES.getPassword())
                .withEnv("SPRING_RABBITMQ_HOST", "rabbit").withEnv("SPRING_RABBITMQ_USERNAME", "smp")
                .withEnv("SPRING_RABBITMQ_PASSWORD", "smp")
                .waitingFor(Wait.forHttp("/actuator/health").forStatusCode(200));
    }

    private static void stub(String method, String url, Map<String, Object> body) throws Exception {
        String mapping = JSON.writeValueAsString(Map.of("request", Map.of("method", method, "urlPath", url),
                "response", Map.of("status", 200, "jsonBody", body,
                        "headers", Map.of("Content-Type", "application/json"))));
        assertThat(send(WIREMOCK, "/__admin/mappings", "POST", mapping).statusCode()).isEqualTo(201);
    }

    private static void verifyStubCalledOnce(String method, String url) throws Exception {
        String pattern = JSON.writeValueAsString(Map.of("method", method, "urlPath", url));
        HttpResponse<String> response = send(WIREMOCK, "/__admin/requests/count", "POST", pattern);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(JSON.readTree(response.body()).path("count").asInt()).isEqualTo(1);
    }

    private static HttpResponse<String> send(GenericContainer<?> container, String path, String method, String body)
            throws Exception {
        URI uri = URI.create("http://" + container.getHost() + ":" + container.getMappedPort(8080) + path);
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                .build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @AfterAll
    static void closeAmqpConnection() {
        if (rabbitConnection != null) {
            rabbitConnection.destroy();
        }
    }
}

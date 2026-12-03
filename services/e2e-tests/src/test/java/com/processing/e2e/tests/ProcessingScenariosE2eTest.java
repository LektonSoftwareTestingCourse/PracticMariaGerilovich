package com.processing.e2e.tests;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.restassured.config.HttpClientConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.testng.ITestResult;
import org.testng.IMethodInstance;
import org.testng.IMethodInterceptor;
import org.testng.ITestContext;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Listeners;
import org.testng.annotations.Test;
import org.testng.asserts.SoftAssert;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

@Test(singleThreaded = true)
@Listeners(ProcessingScenariosE2eTest.ScenarioOrder.class)
public class ProcessingScenariosE2eTest {
    private static final String GATEWAY = System.getProperty("gateway.url", "http://localhost:8080");
    private static final String AUTH = System.getProperty("authorization.url", "http://localhost:8083");
    private static final String RABBIT = System.getProperty("rabbit.url", "http://localhost:15672");
    private static final String JDBC = System.getProperty("db.url", "jdbc:postgresql://localhost:5432/smp_db");
    private static final String DB_USER = System.getProperty("db.user", "smp_user");
    private static final String DB_PASSWORD = System.getProperty("db.password", "smp_password");
    private static final Path EVIDENCE = Path.of(System.getProperty("evidence.directory", "target/practice-7-evidence"));
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AtomicInteger NEXT_STAN = new AtomicInteger(ThreadLocalRandom.current().nextInt(1_000_000));
    private static final Duration TRACE_TIMEOUT = Duration.ofSeconds(15);
    private static final RestAssuredConfig HTTP = RestAssuredConfig.config().httpClient(
            HttpClientConfig.httpClientConfig().setParam("http.connection.timeout", 2000)
                    .setParam("http.socket.timeout", 20000));

    private Map<String, Object> evidence;
    private String pan;
    private String stan;
    private String terminalId;
    private String merchantId;
    private long initialBalance;

    @BeforeClass
    public void waitForStack() {
        Map<String, String> health = Map.of(
                GATEWAY, "/health", AUTH, "/health",
                System.getProperty("cards.url", "http://localhost:8081"), "/health",
                System.getProperty("switch.url", "http://localhost:8082"), "/health",
                System.getProperty("logger.url", "http://localhost:8088"), "/health",
                System.getProperty("bin.url", "http://localhost:8096"), "/actuator/health",
                System.getProperty("notification.url", "http://localhost:8097"), "/actuator/health");
        await().alias("all E2E dependencies are healthy")
                .atMost(Duration.ofSeconds(Long.getLong("stack.timeout.seconds", 120)))
                .pollInterval(Duration.ofSeconds(2)).ignoreExceptions().until(() -> {
                    for (var entry : health.entrySet()) {
                        if (!healthy(entry.getKey(), entry.getValue())) {
                            return false;
                        }
                    }
                    return !rows("select 1 as ready").isEmpty();
                });
    }

    @BeforeMethod
    public void isolateScenario() {
        pan = null;
        stan = String.format("%06d", Math.floorMod(NEXT_STAN.getAndIncrement(), 1_000_000));
        terminalId = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
        merchantId = UUID.randomUUID().toString().replace("-", "").substring(0, 15).toUpperCase();
        evidence = new LinkedHashMap<>();
        evidence.put("startedAt", Instant.now().toString());
        evidence.put("stan", stan);
        evidence.put("terminalId", terminalId);
        evidence.put("merchantId", merchantId);
    }

    @Test(description = "SC-001: APPROVED purchase reserves the exact amount and reaches both consumers")
    public void purchaseApproved() throws Exception {
        createCard(1_000_000, 5_000_000);
        Response response = purchase(150_000);
        SoftAssert checks = new SoftAssert();
        check(checks, "response", () -> assertAuthorization(response, "APPROVED", "00"));
        check(checks, "data", () -> {
            assertBalance(850_000);
            assertReservation(response, 150_000, "RESERVED");
            assertUsage(150_000);
        });
        check(checks, "async trace", () -> {
            assertLogged(response, 150_000, "APPROVED");
            assertNotification(response, "CardServiceReserveEvent");
        });
        checks.assertAll();
    }

    @Test(description = "SC-002: insufficient funds returns 51 without reservation or limit changes")
    public void insufficientFunds() throws Exception {
        createCard(100_000, 5_000_000);
        Map<String, Object> before = moneyState();
        Response response = purchase(150_000);
        assertDecline(response, "51", 150_000, before);
    }

    @Test(description = "SC-003: daily limit returns 61 without changing money or usage counters")
    public void dailyLimitExceeded() throws Exception {
        createCard(1_000_000, 100_000);
        Map<String, Object> before = moneyState();
        Response response = purchase(150_000);
        assertDecline(response, "61", 150_000, before);
    }

    @Test(description = "SC-004: rollback restores money once for the same RRN")
    public void rollbackIsIdempotent() throws Exception {
        createCard(1_000_000, 5_000_000);
        Response response = purchase(150_000);
        assertAuthorization(response, "APPROVED", "00");
        assertBalance(850_000);
        assertReservation(response, 150_000, "RESERVED");
        assertUsage(150_000);
        // Establish the original purchase trace before returning the money.
        assertLogged(response, 150_000, "APPROVED");
        assertNotification(response, "CardServiceReserveEvent");
        List<Map<String, String>> usageBefore = usage();

        Map<String, Object> request = Map.of("pan", pan, "rrn", response.jsonPath().getString("rrn"), "amount", 150_000);
        Response first = gateway().body(request).post("/api/cards/{pan}/rollback", pan);
        recordResponse("rollback", first);
        SoftAssert checks = new SoftAssert();
        check(checks, "rollback response", () -> {
            assertEquals(first.statusCode(), 200, first.asString());
            assertMoney(first.jsonPath().getString("availableBalance"), 1_000_000);
        });
        check(checks, "rollback data", () -> {
            assertBalance(1_000_000);
            assertReservation(response, 150_000, "ROLLED_BACK");
            assertEquals(usage(), usageBefore, "direct CMS rollback must not add limit usage");
            assertEquals(rows("select rollback_amount from reservation_rollbacks where pan = ?", pan).size(), 1);
        });
        evidence.put("afterFirstRollback", snapshot());

        Response repeat = gateway().body(request).post("/api/cards/{pan}/rollback", pan);
        recordResponse("repeatRollback", repeat);
        check(checks, "repeated rollback response", () -> assertEquals(repeat.statusCode(), 409, repeat.asString()));
        check(checks, "repeated rollback data", () -> {
            assertBalance(1_000_000);
            assertReservation(response, 150_000, "ROLLED_BACK");
            var rollbacks = rows("select rollback_amount from reservation_rollbacks where pan = ?", pan);
            assertEquals(rollbacks.size(), 1, "exactly one refund");
            assertMoney(rollbacks.getFirst().get("rollback_amount"), 150_000);
        });
        check(checks, "rollback async trace", () -> {
            assertLogged(response, 150_000, "APPROVED");
            assertNotification(response, "CardServiceRollbackEvent");
            await().during(Duration.ofSeconds(5)).atMost(Duration.ofSeconds(7)).untilAsserted(() ->
                    assertEquals(rows("select id from outbox_event where payload::jsonb ->> 'pan' = ? "
                            + "and event_type = 'CardServiceRollbackEvent'", pan).size(), 1, "one refund event"));
        });
        checks.assertAll();
    }

    @Test(description = "SC-005: malformed log message reaches DLQ without altering the approved purchase")
    public void malformedEventDeadLettered() throws Exception {
        createCard(1_000_000, 5_000_000);
        Response response = purchase(150_000);
        assertAuthorization(response, "APPROVED", "00");
        assertBalance(850_000);
        assertReservation(response, 150_000, "RESERVED");
        assertUsage(150_000);
        assertLogged(response, 150_000, "APPROVED");
        assertNotification(response, "CardServiceReserveEvent");
        Map<String, Object> before = moneyState();
        String marker = "SC-005-" + UUID.randomUUID();
        String invalidPayload = JSON.writeValueAsString(Map.of("pan", pan, "stan", stan,
                "rrn", response.jsonPath().getString("rrn"), "amount", marker));
        evidence.put("invalidLogMessage", invalidPayload);
        Response published = rabbit().body(Map.of("routing_key", "transaction.log", "payload", invalidPayload,
                "payload_encoding", "string", "properties", Map.of("content_type", "application/json")))
                .post("/api/exchanges/%2F/smp.transactions/publish");
        recordResponse("invalidLogPublish", published);
        assertEquals(published.statusCode(), 200, published.asString());
        assertTrue(published.jsonPath().getBoolean("routed"), "malformed message must reach the consumer queue");

        await().alias("own malformed message in transaction-log-dlq").atMost(TRACE_TIMEOUT).untilAsserted(() -> {
            Response dlq = rabbit().body(Map.of("count", 100, "ackmode", "ack_requeue_true",
                    "encoding", "auto", "truncate", 10000)).post("/api/queues/%2F/transaction-log-dlq/get");
            recordResponse("dlq", dlq);
            assertEquals(dlq.statusCode(), 200, dlq.asString());
            List<Map<String, Object>> messages = dlq.jsonPath().getList("$");
            var own = messages.stream().filter(message -> invalidPayload.equals(message.get("payload"))).toList();
            assertTrue(!own.isEmpty(), "DLQ must contain the exact payload with the unique marker " + marker);
            assertTrue(JSON.writeValueAsString(own.getFirst().get("properties")).contains("rejected"),
                    "dead-letter headers must confirm consumer rejection");
        });
        assertEquals(moneyState(), before, "invalid log message must not change money or create another reserve");
        assertLogged(response, 150_000, "APPROVED");
    }

    private void createCard(long balance, long dailyLimit) throws Exception {
        initialBalance = balance;
        Map<String, Object> request = Map.of("bin", "400000", "cardholderName", "MARIA GERILOVICH",
                "currencyCode", "643", "initialBalance", balance, "dailyLimit", dailyLimit, "monthlyLimit", 50_000_000);
        evidence.put("createCardRequest", request);
        Response response = gateway().body(request).post("/api/cards");
        recordResponse("createCard", response);
        assertEquals(response.statusCode(), 201, response.asString());
        pan = response.jsonPath().getString("pan");
        assertNotNull(pan);
        assertEquals(response.jsonPath().getString("status"), "ACTIVE");
        evidence.put("pan", pan);
        evidence.put("before", snapshot());
    }

    private Response purchase(long amount) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("mti", "0100");
        request.put("stan", stan);
        request.put("pan", pan);
        request.put("processingCode", "000000");
        request.put("amount", amount);
        request.put("currencyCode", "643");
        request.put("transmissionDateTime", Instant.now().toString());
        request.put("terminalId", terminalId);
        request.put("merchantId", merchantId);
        request.put("mcc", "5411");
        request.put("acquirerId", "ACQ001");
        evidence.put("purchaseRequest", request);
        Response response = gateway().body(request).post("/api/transactions");
        recordResponse("purchase", response);
        return response;
    }

    private void assertDecline(Response response, String code, long amount, Map<String, Object> before) {
        SoftAssert checks = new SoftAssert();
        check(checks, "response", () -> assertAuthorization(response, "DECLINED", code));
        check(checks, "data", () -> {
            assertBalance(initialBalance);
            assertEquals(moneyState(), before, "no money, reservation or usage changes");
        });
        check(checks, "async trace", () -> {
            assertLogged(response, amount, "DECLINED");
            await().during(Duration.ofSeconds(5)).atMost(Duration.ofSeconds(7)).untilAsserted(() -> {
                assertTrue(notifications("CardServiceReserveEvent").isEmpty(), "no reserve notification");
                assertTrue(rows("select id from outbox_event where payload::jsonb ->> 'pan' = ?", pan).isEmpty(),
                        "decline must not create card outbox events");
            });
        });
        checks.assertAll();
    }

    private void assertAuthorization(Response response, String status, String code) {
        assertEquals(response.statusCode(), 200, response.asString());
        assertEquals(response.jsonPath().getString("status"), status);
        assertEquals(response.jsonPath().getString("responseCode"), code);
        assertEquals(response.jsonPath().getString("stan"), stan);
        if ("APPROVED".equals(status)) {
            String rrn = response.jsonPath().getString("rrn");
            String authCode = response.jsonPath().getString("authCode");
            assertNotNull(rrn, "RRN");
            assertTrue(rrn.matches("[0-9]{12}"), "12 digit RRN");
            assertNotNull(authCode, "authCode");
            assertTrue(authCode.matches("[A-Z0-9]{6}"), "6 character authCode");
        } else {
            assertNull(response.jsonPath().getString("rrn"));
            assertNull(response.jsonPath().getString("authCode"));
        }
    }

    private void assertBalance(long expected) throws SQLException {
        // A distinct query prevents a previously cached card response from hiding the current balance.
        Response card = gateway().queryParam("observation", UUID.randomUUID().toString()).get("/api/cards/{pan}", pan);
        recordResponse("cardObservation", card);
        assertEquals(card.statusCode(), 200, card.asString());
        assertMoney(card.jsonPath().getString("availableBalance"), expected);
        assertMoney(rows("select available_balance from cards where pan = ?", pan).getFirst()
                .get("available_balance"), expected);
    }

    private void assertReservation(Response response, long amount, String status) throws SQLException {
        var reservations = rows("select rrn, reservation_amount, status from reservations where pan = ?", pan);
        assertEquals(reservations.size(), 1, "one reservation for this card");
        var reservation = reservations.getFirst();
        assertEquals(reservation.get("rrn"), response.jsonPath().getString("rrn"));
        assertMoney(reservation.get("reservation_amount"), amount);
        assertEquals(reservation.get("status"), status);
    }

    private List<Map<String, String>> usage() throws SQLException {
        return rows("select usage_date, daily_amount, monthly_amount from limit_usage where pan = ? order by usage_date", pan);
    }

    private void assertUsage(long amount) throws SQLException {
        var counters = usage();
        assertEquals(counters.size(), 1);
        assertMoney(counters.getFirst().get("daily_amount"), amount);
        assertMoney(counters.getFirst().get("monthly_amount"), amount);
    }

    private void assertLogged(Response response, long amount, String status) {
        await().alias("Logger stores the transaction for " + pan).atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> {
                    Response search = search();
                    recordResponse("loggerSearch", search);
                    assertEquals(search.statusCode(), 200, search.asString());
                    assertEquals(search.jsonPath().getInt("total"), 1, "one logged transaction for the new PAN");
                    assertEquals(search.jsonPath().getString("transactions[0].pan"), pan);
                    assertEquals(search.jsonPath().getString("transactions[0].stan"), stan);
                    assertEquals(search.jsonPath().getString("transactions[0].terminalId"), terminalId);
                    assertEquals(search.jsonPath().getString("transactions[0].status"), status);
                    assertMoney(search.jsonPath().getString("transactions[0].amount"), amount);
                    assertEquals(search.jsonPath().getString("transactions[0].rrn"), response.jsonPath().getString("rrn"));
                    assertEquals(search.jsonPath().getString("transactions[0].authCode"),
                            response.jsonPath().getString("authCode"));
                    var stored = rows("select stan, rrn, status, amount from transactions where pan = ?", pan);
                    assertEquals(stored.size(), 1);
                    assertEquals(stored.getFirst().get("stan"), stan);
                    assertEquals(stored.getFirst().get("status"), status);
                    assertMoney(stored.getFirst().get("amount"), amount);
                });
    }

    private void assertNotification(Response response, String eventType) {
        await().alias(eventType + " delivered for " + pan).atMost(TRACE_TIMEOUT).untilAsserted(() -> {
            var delivered = notifications(eventType);
            assertTrue(!delivered.isEmpty(), "notification for this PAN and event type");
            for (var notification : delivered) {
                assertEquals(notification.get("rrn"), response.jsonPath().getString("rrn"));
                assertMoney(notification.get("amount"), 150_000);
            }
            var outbox = rows("select status from outbox_event where payload::jsonb ->> 'pan' = ? and event_type = ?",
                    pan, eventType);
            assertEquals(outbox.size(), 1);
            assertEquals(outbox.getFirst().get("status"), "PROCESSED");
        });
    }

    private List<Map<String, String>> notifications(String eventType) throws SQLException {
        return rows("select payload ->> 'rrn' as rrn, payload ->> 'amount' as amount from card_notifications "
                + "where payload ->> 'pan' = ? and event_type = ?", pan, eventType);
    }

    private Map<String, Object> moneyState() throws SQLException {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("cards", rows("select available_balance from cards where pan = ?", pan));
        state.put("limit_usage", usage());
        state.put("reservations", rows("select rrn, reservation_amount, status from reservations where pan = ?", pan));
        state.put("reservation_rollbacks", rows("select rrn, rollback_amount from reservation_rollbacks where pan = ?", pan));
        return state;
    }

    private Map<String, Object> snapshot() throws SQLException {
        Map<String, Object> state = moneyState();
        state.put("capturedAt", Instant.now().toString());
        state.put("transactions", rows("select * from transactions where pan = ?", pan));
        state.put("outbox", rows("select * from outbox_event where payload::jsonb ->> 'pan' = ?", pan));
        state.put("notifications", rows("select * from card_notifications where payload ->> 'pan' = ?", pan));
        return state;
    }

    private static List<Map<String, String>> rows(String sql, String... parameters) throws SQLException {
        try (var connection = DriverManager.getConnection(JDBC, DB_USER, DB_PASSWORD);
                var statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(5);
            for (int i = 0; i < parameters.length; i++) {
                statement.setString(i + 1, parameters[i]);
            }
            try (var result = statement.executeQuery()) {
                List<Map<String, String>> rows = new ArrayList<>();
                while (result.next()) {
                    Map<String, String> row = new LinkedHashMap<>();
                    for (int i = 1; i <= result.getMetaData().getColumnCount(); i++) {
                        row.put(result.getMetaData().getColumnLabel(i), result.getString(i));
                    }
                    rows.add(row);
                }
                return rows;
            }
        }
    }

    private static RequestSpecification rabbit() {
        return given().config(HTTP).baseUri(RABBIT).urlEncodingEnabled(false).auth().preemptive()
                .basic(System.getProperty("rabbit.user", "smp"), System.getProperty("rabbit.password", "smp"))
                .contentType("application/json");
    }

    private static boolean healthy(String baseUri, String path) {
        try {
            return given().config(HTTP).baseUri(baseUri).get(path).statusCode() == 200;
        } catch (Exception unavailable) {
            return false;
        }
    }

    private static RequestSpecification gateway() {
        return given().config(HTTP).baseUri(GATEWAY).contentType("application/json");
    }

    private Response search() {
        // The current Logger filters by PAN; STAN alone is not a supported filter.
        return gateway().queryParam("pan", pan).get("/api/transactions/search");
    }

    private void recordResponse(String key, Response response) {
        evidence.put(key, Map.of("httpStatus", response.statusCode(), "body", response.asString()));
    }

    private static void assertMoney(String actual, long expected) {
        assertNotNull(actual, "amount must be present");
        assertEquals(new BigDecimal(actual).compareTo(BigDecimal.valueOf(expected)), 0, "amount: " + actual);
    }

    private static void check(SoftAssert checks, String link, CheckedAction action) {
        try {
            action.run();
        } catch (Exception | AssertionError failure) {
            checks.fail(link + ": " + failure.getMessage(), failure);
        }
    }

    /** Two explicit method orders exercise data isolation. */
    public static class ScenarioOrder implements IMethodInterceptor {
        @Override
        public List<IMethodInstance> intercept(List<IMethodInstance> methods, ITestContext context) {
            var ordered = new ArrayList<>(methods);
            Comparator<IMethodInstance> order = Comparator.comparing(method -> method.getMethod().getMethodName());
            ordered.sort(Boolean.getBoolean("e2e.reverse") ? order.reversed() : order);
            return ordered;
        }
    }

    @AfterMethod(alwaysRun = true)
    public void saveEvidence(ITestResult result) throws IOException {
        if (evidence == null) {
            return;
        }
        evidence.put("test", result.getMethod().getMethodName());
        evidence.put("testngStatus", result.getStatus());
        evidence.put("finishedAt", Instant.now().toString());
        if (result.getThrowable() != null) {
            evidence.put("failure", result.getThrowable().toString());
        }
        if (pan != null) {
            try {
                evidence.put("after", snapshot());
                recordResponse("finalLoggerSearch", search());
            } catch (Exception failure) {
                evidence.put("snapshotError", failure.toString());
            }
        }
        Files.createDirectories(EVIDENCE);
        Path file = EVIDENCE.resolve(result.getMethod().getMethodName() + "-" + UUID.randomUUID() + ".json");
        String report = JSON.writerWithDefaultPrettyPrinter().writeValueAsString(evidence);
        Files.writeString(file, report + System.lineSeparator());
    }

    @FunctionalInterface
    private interface CheckedAction {
        void run() throws Exception;
    }
}

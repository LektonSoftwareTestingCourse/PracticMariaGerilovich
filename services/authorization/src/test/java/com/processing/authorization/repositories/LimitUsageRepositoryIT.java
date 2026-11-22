package com.processing.authorization.repositories;

import com.processing.authorization.entities.LimitUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=update")
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LimitUsageRepositoryIT {

    private static final LocalDate DATE = LocalDate.of(2026, 6, 15);

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private LimitUsageRepository repository;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;

    private TransactionTemplate transaction;
    private String pan;

    @BeforeEach
    void cleanDatabase() {
        transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.executeWithoutResult(status -> jdbc.execute("TRUNCATE limit_usage RESTART IDENTITY CASCADE"));
        pan = "400000" + ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L);
    }

    @Test
    void shouldInsertFirstUsageAndReturnOne() {
        int changed = upsert(DATE, "125", "1000", "10000");

        assertThat(changed).isEqualTo(1);
        assertUsage(DATE, "125", "125", 1);
    }

    @Test
    void shouldIncrementBothAmountsWithoutCreatingDuplicate() {
        assertThat(upsert(DATE, "125", "1000", "10000")).isEqualTo(1);
        LimitUsage before = readUsage(DATE);

        int changed = upsert(DATE, "75", "1000", "10000");

        assertThat(changed).isEqualTo(1);
        assertUsage(DATE, "200", "200", 1);
        assertThat(readUsage(DATE).getId()).isEqualTo(before.getId());
    }

    @Test
    void shouldAcceptExactDailyLimitAndRejectOverflowWithoutChangingRow() {
        assertThat(upsert(DATE, "900", "1000", "10000")).isEqualTo(1);
        assertThat(upsert(DATE, "100", "1000", "10000")).isEqualTo(1);
        LimitUsage before = readUsage(DATE);

        int changed = upsert(DATE, "1", "1000", "10000");

        assertThat(changed).isZero();
        assertUsage(DATE, "1000", "1000", 1);
        assertThat(readUsage(DATE)).usingRecursiveComparison().isEqualTo(before);
    }

    @Test
    void shouldCarryMonthlyUsageToNextDayAndRejectMonthlyOverflow() {
        assertThat(upsert(DATE.minusDays(1), "900", "1000", "1000")).isEqualTo(1);
        assertThat(upsert(DATE, "100", "1000", "1000")).isEqualTo(1);
        LimitUsage before = readUsage(DATE);

        int changed = upsert(DATE, "1", "1000", "1000");

        assertThat(changed).isZero();
        assertUsage(DATE, "100", "1000", 2);
        assertThat(readUsage(DATE)).usingRecursiveComparison().isEqualTo(before);
    }

    @ParameterizedTest
    @CsvSource({"1001,1000,10000", "1001,10000,1000"})
    void shouldNotInsertFirstUsageAboveEitherLimit(String amount, String dailyLimit, String monthlyLimit) {
        int changed = upsert(DATE, amount, dailyLimit, monthlyLimit);

        assertThat(changed).isZero();
        transaction.executeWithoutResult(status -> assertThat(repository.count()).isZero());
    }

    private int upsert(LocalDate date, String amount, String dailyLimit, String monthlyLimit) {
        return transaction.execute(status -> repository.upsertLimitUsage(pan, date, new BigDecimal(amount),
                new BigDecimal(dailyLimit), new BigDecimal(monthlyLimit)));
    }

    private LimitUsage readUsage(LocalDate date) {
        return transaction.execute(status -> findUsage(date));
    }

    private LimitUsage findUsage(LocalDate date) {
        return repository.findAll().stream().filter(usage -> pan.equals(usage.getPan())
                && date.equals(usage.getUsageDate())).findFirst().orElseThrow();
    }

    private void assertUsage(LocalDate date, String dailyAmount, String monthlyAmount, long count) {
        transaction.executeWithoutResult(status -> {
            LimitUsage usage = findUsage(date);
            assertThat(usage.getId()).isNotNull();
            assertThat(usage.getPan()).isEqualTo(pan);
            assertThat(usage.getUsageDate()).isEqualTo(date);
            assertThat(usage.getDailyAmount()).isEqualByComparingTo(dailyAmount);
            assertThat(usage.getMonthlyAmount()).isEqualByComparingTo(monthlyAmount);
            assertThat(repository.count()).isEqualTo(count);
        });
    }
}

package com.processing.cardmanagement.repositories;

import com.processing.cardmanagement.exceptions.PanCollisionException;
import com.processing.cardmanagement.mappers.CardExpiryDateMapper;
import com.processing.cardmanagement.mappers.CardPersistenceMapperImpl;
import com.processing.cardmanagement.models.Card;
import com.processing.cardmanagement.models.CardStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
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
import java.time.Instant;
import java.time.YearMonth;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({CardRepositoryPersistenceAdapter.class, CardPersistenceMapperImpl.class, CardExpiryDateMapper.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class CardRepositoryIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private CardRepository repository;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;

    private TransactionTemplate transaction;

    @BeforeEach
    void cleanDatabase() {
        transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.executeWithoutResult(status -> jdbc.execute(
                "TRUNCATE cards, reservations, reservation_rollbacks, outbox_event RESTART IDENTITY CASCADE"));
    }

    @Test
    void shouldCommitAndReadEveryCardFieldAfterAllMigrations() {
        Card card = newCard(uniquePan());
        transaction.executeWithoutResult(status -> assertThat(jdbc.queryForList(
                "SELECT version FROM flyway_schema_history WHERE success AND type = 'SQL' ORDER BY installed_rank",
                String.class)).containsExactly("5.1", "5.2", "5.3", "5.4", "5.5", "5.6", "5.7", "5.8"));

        transaction.executeWithoutResult(status -> repository.create(card));

        transaction.executeWithoutResult(status -> assertThat(repository.findByPan(card.pan()))
                .hasValueSatisfying(found -> assertThat(found).usingRecursiveComparison()
                        .withComparatorForType(BigDecimal::compareTo, BigDecimal.class).isEqualTo(card)));
    }

    @Test
    void shouldRejectDuplicateActivePanWithoutChangingCommittedCard() {
        Card first = newCard(uniquePan());
        transaction.executeWithoutResult(status -> repository.create(first));

        assertThatThrownBy(() -> transaction.executeWithoutResult(status ->
                repository.create(newCard(first.pan())))).isInstanceOf(PanCollisionException.class);

        transaction.executeWithoutResult(status -> {
            assertThat(repository.findByPan(first.pan())).hasValueSatisfying(card ->
                    assertThat(card.id()).isEqualTo(first.id()));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM cards WHERE pan = ?", Long.class, first.pan()))
                    .isEqualTo(1L);
        });
    }

    @Test
    void shouldReuseDeletedPanBecauseUniqueIndexIsPartial() {
        Card deleted = newCard(uniquePan()).deleted();
        transaction.executeWithoutResult(status -> repository.create(deleted));
        Card replacement = newCard(deleted.pan());

        transaction.executeWithoutResult(status -> repository.create(replacement));

        transaction.executeWithoutResult(status -> {
            assertThat(repository.findByPan(deleted.pan())).hasValueSatisfying(card -> {
                assertThat(card.id()).isEqualTo(replacement.id());
                assertThat(card.status()).isEqualTo(CardStatus.ACTIVE);
            });
            // Native SQL sees the DELETED row hidden by @SQLRestriction.
            assertThat(jdbc.queryForObject("SELECT count(*) FROM cards WHERE pan = ?", Long.class, deleted.pan()))
                    .isEqualTo(2L);
            assertThat(jdbc.queryForObject("SELECT status FROM cards WHERE id = ?", String.class, deleted.id()))
                    .isEqualTo("DELETED");
        });
    }

    private static String uniquePan() {
        return "400000" + ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L);
    }

    private static Card newCard(String pan) {
        return new Card(UUID.randomUUID(), pan, "400000", "MARIA GERILOVICH", YearMonth.of(2035, 12),
                CardStatus.ACTIVE, "643", new BigDecimal("150000"), new BigDecimal("300000"),
                new BigDecimal("100000"), "ISS001", Instant.parse("2026-01-15T10:20:30.123456Z"));
    }
}

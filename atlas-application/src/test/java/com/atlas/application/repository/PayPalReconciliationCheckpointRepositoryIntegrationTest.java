package com.atlas.application.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Testcontainers
@SpringBootTest
class PayPalReconciliationCheckpointRepositoryIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.6");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PayPalReconciliationCheckpointRepository firstInstance;

    private PayPalReconciliationCheckpointRepository secondInstance;

    @BeforeEach
    void createCheckpointSchemaAndCleanRows() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS payment_provider_reconciliation_checkpoint (
                    job_key varchar(64) PRIMARY KEY,
                    last_successful_at timestamp with time zone,
                    last_completed_at timestamp with time zone,
                    lease_token uuid,
                    lease_until timestamp with time zone,
                    updated_at timestamp with time zone NOT NULL,
                    CHECK ((lease_token IS NULL) = (lease_until IS NULL))
                )
                """);
        jdbc.update("DELETE FROM payment_provider_reconciliation_checkpoint WHERE job_key LIKE 'test-%'");
        secondInstance = new PayPalReconciliationCheckpointRepository(jdbc);
    }

    @Test
    void twoInstancesCannotClaimTheSameDueRun() throws Exception {
        String job = "test-two-instance-claim";
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> claimAtBarrier(firstInstance, job, ready, start));
            var second = executor.submit(() -> claimAtBarrier(secondInstance, job, ready, start));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
    }

    @Test
    void expiredLeaseFencesOldOwnerAndOnlySuccessfulCompletionAdvancesCursor() {
        String job = "test-lease-fence";
        UUID oldOwner = UUID.randomUUID();
        UUID newOwner = UUID.randomUUID();
        Instant completedThrough = Instant.parse("2026-11-29T00:00:00Z");

        assertThat(firstInstance.claim(job, oldOwner)).isTrue();
        assertThat(secondInstance.claim(job, newOwner)).isFalse();
        jdbc.update("UPDATE payment_provider_reconciliation_checkpoint "
                + "SET lease_until = CURRENT_TIMESTAMP - INTERVAL '1 second' WHERE job_key = ?", job);

        assertThat(secondInstance.claim(job, newOwner)).isTrue();
        assertThat(firstInstance.complete(job, oldOwner, completedThrough)).isFalse();
        assertThat(firstInstance.lastSuccessfulAt(job)).isEmpty();
        assertThat(secondInstance.complete(job, newOwner, completedThrough)).isTrue();
        assertThat(firstInstance.lastSuccessfulAt(job)).contains(completedThrough);
        assertThat(firstInstance.claim(job, UUID.randomUUID())).isFalse();
    }

    private static boolean claimAtBarrier(PayPalReconciliationCheckpointRepository repository, String job,
            CountDownLatch ready, CountDownLatch start) throws InterruptedException {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("claim barrier timed out");
        return repository.claim(job, UUID.randomUUID());
    }
}

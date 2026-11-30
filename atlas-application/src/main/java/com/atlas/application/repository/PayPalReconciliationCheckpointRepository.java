package com.atlas.application.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Shared DB checkpoint and lease; a JVM scheduler never owns global reconciliation state. */
@Repository
public class PayPalReconciliationCheckpointRepository {
    private static final String CLAIM = """
            INSERT INTO payment_provider_reconciliation_checkpoint
                (job_key, last_successful_at, last_completed_at, lease_token, lease_until, updated_at)
            VALUES (?, NULL, NULL, ?, CURRENT_TIMESTAMP + INTERVAL '60 seconds', CURRENT_TIMESTAMP)
            ON CONFLICT (job_key) DO UPDATE
            SET lease_token = EXCLUDED.lease_token,
                lease_until = EXCLUDED.lease_until,
                updated_at = CURRENT_TIMESTAMP
            WHERE (payment_provider_reconciliation_checkpoint.lease_until IS NULL
               OR payment_provider_reconciliation_checkpoint.lease_until < CURRENT_TIMESTAMP)
              AND (payment_provider_reconciliation_checkpoint.last_completed_at IS NULL
               OR payment_provider_reconciliation_checkpoint.last_completed_at < CURRENT_TIMESTAMP - INTERVAL '24 hours')
            RETURNING job_key
            """;

    private final JdbcTemplate jdbc;

    public PayPalReconciliationCheckpointRepository(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc);
    }

    public boolean claim(String jobKey, UUID leaseToken) {
        return !jdbc.query(CLAIM, (resultSet, rowNumber) -> resultSet.getString(1), jobKey, leaseToken).isEmpty();
    }

    public boolean renew(String jobKey, UUID leaseToken) {
        return jdbc.update("""
                UPDATE payment_provider_reconciliation_checkpoint
                SET lease_until = CURRENT_TIMESTAMP + INTERVAL '60 seconds', updated_at = CURRENT_TIMESTAMP
                WHERE job_key = ? AND lease_token = ? AND lease_until > CURRENT_TIMESTAMP
                """, jobKey, leaseToken) == 1;
    }

    public Optional<Instant> lastSuccessfulAt(String jobKey) {
        List<Timestamp> values = jdbc.query("""
                SELECT last_successful_at
                FROM payment_provider_reconciliation_checkpoint
                WHERE job_key = ?
                """, (resultSet, rowNumber) -> resultSet.getTimestamp(1), jobKey);
        return values.stream().filter(Objects::nonNull).map(Timestamp::toInstant).findFirst();
    }

    public boolean complete(String jobKey, UUID leaseToken, Instant completedThrough) {
        return jdbc.update("""
                UPDATE payment_provider_reconciliation_checkpoint
                SET last_successful_at = ?, last_completed_at = CURRENT_TIMESTAMP,
                    lease_token = NULL, lease_until = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE job_key = ? AND lease_token = ? AND lease_until > CURRENT_TIMESTAMP
                """, Timestamp.from(completedThrough), jobKey, leaseToken) == 1;
    }

    public boolean release(String jobKey, UUID leaseToken) {
        return jdbc.update("""
                UPDATE payment_provider_reconciliation_checkpoint
                SET lease_token = NULL, lease_until = NULL, updated_at = CURRENT_TIMESTAMP
                WHERE job_key = ? AND lease_token = ?
                """, jobKey, leaseToken) == 1;
    }
}

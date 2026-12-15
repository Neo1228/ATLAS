package com.atlas.application.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 공유 DB checkpoint와 lease. JVM 스케줄러는 전역 대조 상태를 소유하지 않는다. */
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

    /** 한 윈도우를 끝낼 때마다 cursor만 전진시킨다. lease는 유지해 다음 윈도우를 같은 소유자가 이어간다. */
    public boolean advance(String jobKey, UUID leaseToken, Instant completedThrough) {
        return jdbc.update("""
                UPDATE payment_provider_reconciliation_checkpoint
                SET last_successful_at = ?, updated_at = CURRENT_TIMESTAMP
                WHERE job_key = ? AND lease_token = ? AND lease_until > CURRENT_TIMESTAMP
                """, Timestamp.from(completedThrough), jobKey, leaseToken) == 1;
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

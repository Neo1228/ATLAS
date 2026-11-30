package com.atlas.payment.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Persists pull snapshot identity separately from PayPal webhook event IDs. */
@Repository
public class PaymentProviderPullObservationRepository {
    private final JdbcTemplate jdbc;

    public PaymentProviderPullObservationRepository(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc);
    }

    public boolean insert(String resourceType, String resourceId, String factsHash, Instant observedAt) {
        return jdbc.update("""
                INSERT INTO payment_provider_pull_observation
                    (resource_type, provider_resource_id, facts_hash, observed_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (resource_type, provider_resource_id, facts_hash) DO NOTHING
                """, resourceType, resourceId, factsHash, Timestamp.from(observedAt)) == 1;
    }
}

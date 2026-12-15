package com.atlas.admission;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.admission.dto.response.AdmissionResponse;
import com.atlas.admission.service.AdmissionService;
import com.atlas.support.SharedPostgresContainer;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.assertj.core.data.Offset;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Testcontainers
@SpringBootTest
class AdmissionFairnessMetricsIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        registry.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
    }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate transactions;
    @Autowired private AdmissionService admission;

    @Test
    void aggregatesWorstJainRepeatShareAndExpiredWaiterRatio() {
        UUID sellerId = UUID.randomUUID();
        String skuId = "fairness-" + UUID.randomUUID();
        transactions.executeWithoutResult(status -> {
            jdbc.execute("SET LOCAL session_replication_role = replica");
            insertTicket(sellerId, skuId, "buyer-a", 1, "CHECKOUT_ACTIVE", true);
            insertTicket(sellerId, skuId, "buyer-a", 2, "CHECKOUT_ACTIVE", true);
            insertTicket(sellerId, skuId, "buyer-b", 3, "CHECKOUT_ACTIVE", true);
            insertTicket(sellerId, skuId, "buyer-c", 4, "CHECKOUT_ACTIVE", true);
            insertTicket(sellerId, skuId, "buyer-d", 5, "EXPIRED", false);
        });

        AdmissionResponse.FairnessSnapshot snapshot = admission.fairnessSnapshot();

        assertThat(snapshot.worstJainIndex()).isCloseTo(16.0 / 18.0, within(1e-9));
        assertThat(snapshot.maxRepeatShare()).isCloseTo(1.0 / 3.0, within(1e-9));
        assertThat(snapshot.waiterExpiredRatio()).isCloseTo(1.0 / 5.0, within(1e-9));
    }

    private void insertTicket(UUID sellerId, String skuId, String buyerRef, long sequence,
            String status, boolean slotHeld) {
        jdbc.update("""
                INSERT INTO admission_ticket
                    (ticket_id, campaign_id, seller_id, sku_id, buyer_ref, idempotency_key, sequence,
                     buyer_priority, status, expires_at, created_at, checkout_slot_acquired_at, checkout_slot_held)
                VALUES (?, NULL, ?, ?, ?, ?, ?, 0, ?, now() + interval '1 hour', now(), ?, ?)
                """, UUID.randomUUID(), sellerId, skuId, buyerRef, "key-" + sequence, sequence,
                status, slotHeld ? Timestamp.from(Instant.now()) : null, slotHeld);
    }

    private static Offset<Double> within(double value) {
        return Offset.offset(value);
    }
}

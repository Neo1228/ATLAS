package com.atlas.application.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.payment.model.ProviderAdjustmentStatus;
import com.atlas.payment.repository.PaymentProviderAdjustmentRepository;
import com.atlas.support.SharedPostgresContainer;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * pull로 처음 알게 된 분쟁은 대응하는 webhook event id가 없다(ADR-0119).
 * V24가 두 열을 nullable로 만들기 전에는 이 INSERT가 NOT NULL로 실패해, 웹훅을 잃은 분쟁을 복구할 수 없었다.
 */
@Testcontainers
@SpringBootTest
class PaymentProviderAdjustmentPullOriginIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private PaymentProviderAdjustmentRepository adjustments;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void pullDisputeWithoutWebhookEventIdIsInserted() {
        UUID adjustmentId = UUID.randomUUID();
        String disputeId = "DISPUTE-PULL-" + adjustmentId;

        boolean inserted = adjustments.insertDispute(adjustmentId, disputeId, null, null,
                1_234L, "USD", null, "OPEN", ProviderAdjustmentStatus.REVIEW,
                "DISPUTE_NEEDS_OPERATOR", null, Instant.now());

        assertThat(inserted).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT first_event_id FROM payment_provider_adjustment WHERE adjustment_id = ?
                """, String.class, adjustmentId)).isNull();
        assertThat(jdbc.queryForObject("""
                SELECT last_event_id FROM payment_provider_adjustment WHERE adjustment_id = ?
                """, String.class, adjustmentId)).isNull();
    }
}

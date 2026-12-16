package com.atlas.order.subscription;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.order.service.SubscriptionService;
import com.atlas.support.SharedPostgresContainer;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** EXP-226의 변경 전 반례. 잘못된 종결 결과를 공통 회귀 계약으로 고정하지 않는다. */
@Testcontainers
@SpringBootTest(properties = {"atlas.subscription.strict-transitions=false", "atlas.subscription.billing.enabled=false"})
@EnabledIfEnvironmentVariable(named = "ATLAS_RACE_1341_BASELINE", matches = "true")
class SubscriptionLegacyIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired private SubscriptionService subscriptions;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void thirdFailureOverwritesCancellationWithoutConcurrentRequests() {
        SubscriptionRows rows = new SubscriptionRows(jdbc);
        UUID id = rows.create("baseline", SubscriptionRows.START);
        UUID invoice = rows.open(id, 1);
        subscriptions.recordInvoiceFailure(invoice, "DECLINED");
        subscriptions.recordInvoiceFailure(invoice, "DECLINED");
        subscriptions.cancel("baseline", id);
        assertThat(rows.status(id)).isEqualTo("CANCELLED");
        subscriptions.recordInvoiceFailure(invoice, "DECLINED");
        assertThat(rows.status(id)).isEqualTo("PAST_DUE");
    }

    @Test
    void openInvoicesCanTriggerArrearsAndAPaidInvoiceCanHideAnotherFailedOne() {
        SubscriptionRows rows = new SubscriptionRows(jdbc);
        UUID id = rows.create("baseline", SubscriptionRows.START);
        UUID a = rows.open(id, 2);
        UUID b = rows.open(id, 1);
        subscriptions.recordInvoiceFailure(a, "DECLINED");
        subscriptions.recordInvoiceFailure(a, "DECLINED");
        subscriptions.recordInvoiceFailure(b, "DECLINED");
        assertThat(rows.status(id)).isEqualTo("PAST_DUE");
        subscriptions.recordInvoiceFailure(a, "DECLINED");
        subscriptions.markInvoicePaid(b);
        assertThat(rows.status(id)).isEqualTo("ACTIVE");
        assertThat(rows.failures(id)).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM subscription_invoice WHERE invoice_id = ?",
                String.class, a)).isEqualTo("FAILED");
    }
}

package com.atlas.order.subscription;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.order.dto.response.SubscriptionResponse;
import com.atlas.order.service.SubscriptionService;
import com.atlas.support.SharedPostgresContainer;
import java.util.UUID;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** T8의 두 단계. 같은 PostgreSQL을 두고 첫 Spring 컨텍스트와 그 연결 풀만 종료한다. */
@Testcontainers
@SpringBootTest(properties = {"atlas.subscription.strict-transitions=true", "atlas.subscription.billing.enabled=false"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SubscriptionRestartIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired private SubscriptionService service;
    @Autowired private JdbcTemplate jdbc;
    private SubscriptionService previous;
    private SubscriptionResponse.Invoice snapshot;

    @Test
    @Order(1)
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
    void commitBeforeLosingTheResponse() {
        UUID invoice = SubscriptionRows.openInvoice(jdbc, "restart");
        previous = service;
        snapshot = service.recordInvoiceFailure(invoice, "DECLINED", "first");
        assertThat(new SubscriptionRows(jdbc).attempts(invoice)).isOne();
    }

    @Test
    @Order(2)
    void replayFromAReplacementContextBeforeAcceptingANewAttempt() {
        assertThat(service).isNotSameAs(previous);
        assertThat(snapshot).as("T8 requires the whole test class").isNotNull();
        UUID invoice = snapshot.invoiceId();
        assertThat(service.recordInvoiceFailure(invoice, "DECLINED", "first")).isEqualTo(snapshot);
        assertThat(service.recordInvoiceFailure(invoice, "DECLINED", "second").attemptCount()).isEqualTo(2);
        assertThat(new SubscriptionRows(jdbc).attempts(invoice)).isEqualTo(2);
    }
}

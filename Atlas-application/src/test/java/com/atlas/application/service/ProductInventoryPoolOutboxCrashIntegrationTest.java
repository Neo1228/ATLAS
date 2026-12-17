package com.atlas.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.catalog.repository.ProductInventoryPoolOutboxRepository;
import com.atlas.support.SharedPostgresContainer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 장애 matrix(#1364) 중 worker crash와 lease 만료. claim한 worker가 완료 기록 없이 죽어도 lease 만료 뒤 다른 worker가
 * 이어받고, 죽은 worker의 늦은 완료 기록은 무시되어 한 번만 완료되는지 확인한다.
 */
@Testcontainers
class ProductInventoryPoolOutboxCrashIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    @Test
    void expiredLeaseIsReclaimedAndStaleWorkerCannotComplete() throws IOException {
        String schema = "outbox_crash_" + UUID.randomUUID().toString().replace("-", "");
        new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword())).execute("CREATE SCHEMA " + schema);
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl()
                + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?") + "currentSchema=" + schema,
                POSTGRES.getUsername(), POSTGRES.getPassword()));
        jdbc.execute(new ClassPathResource("db/migration/V87__product_inventory_pool_outbox.sql")
                .getContentAsString(StandardCharsets.UTF_8));
        ProductInventoryPoolOutboxRepository outbox = new ProductInventoryPoolOutboxRepository(jdbc);
        UUID seller = UUID.randomUUID();
        Instant t0 = Instant.parse("2026-12-17T00:00:00Z");
        outbox.enqueue(seller, "sku-1", 5, t0);

        UUID crashed = UUID.randomUUID();
        assertThat(outbox.claimDue(crashed, t0, t0.plusSeconds(30), 10)).hasSize(1);
        assertThat(outbox.claimDue(UUID.randomUUID(), t0.plusSeconds(10), t0.plusSeconds(40), 10))
                .as("lease 만료 전에는 다른 worker가 가져가지 못함").isEmpty();

        UUID successor = UUID.randomUUID();
        Instant afterExpiry = t0.plus(Duration.ofSeconds(31));
        assertThat(outbox.claimDue(successor, afterExpiry, afterExpiry.plusSeconds(30), 10)).hasSize(1);
        assertThat(outbox.markDone(seller, "sku-1", crashed, afterExpiry)).as("죽은 worker의 늦은 완료는 무시").isFalse();
        assertThat(outbox.markDone(seller, "sku-1", successor, afterExpiry)).isTrue();
        assertThat(outbox.markDone(seller, "sku-1", successor, afterExpiry)).as("중복 완료 0건").isFalse();
        assertThat(outbox.status(seller, "sku-1")).contains("DONE");
        assertThat(outbox.pendingCount()).isZero();

        outbox.enqueue(seller, "sku-2", 3, t0);
        UUID immediate = UUID.randomUUID();
        assertThat(outbox.claimOne(seller, "sku-2", immediate, t0, t0.plusSeconds(30))).isPresent();
        assertThat(outbox.claimOne(seller, "sku-2", UUID.randomUUID(), t0, t0.plusSeconds(30)))
                .as("즉시 처리 claim 뒤에는 worker가 같은 행을 가져가지 못함").isEmpty();
        assertThat(outbox.markDone(seller, "sku-2", immediate, t0)).isTrue();
    }
}

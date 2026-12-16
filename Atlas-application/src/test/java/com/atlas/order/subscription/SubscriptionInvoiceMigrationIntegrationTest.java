package com.atlas.order.subscription;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.support.SharedPostgresContainer;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 새 시험 DB에 V67까지 적용한 뒤 이력을 심고 V75가 기존 행을 변경하지 않는지 검증한다. */
@Testcontainers
class SubscriptionInvoiceMigrationIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.createEmpty();

    @Test
    void v75AddsReplayStorageWithoutRewritingPreviouslyCommittedInvoices() {
        Flyway baseline = migrations().target(MigrationVersion.fromVersion("67")).load();
        baseline.migrate();
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo(POSTGRES.getDatabaseName());
        assertThat(jdbc.queryForObject("SELECT to_regclass('subscription_invoice_attempt') IS NULL", Boolean.class))
                .isTrue();
        assertThat(baseline.info().current().getVersion().getVersion()).isEqualTo("67");
        SubscriptionRows rows = new SubscriptionRows(jdbc);
        UUID parent = rows.create("schema-fixture", SubscriptionRows.DUE.plus(SubscriptionRows.PERIOD));
        UUID closed = rows.open(parent, 2);
        UUID open = rows.open(parent, 1);
        jdbc.update("""
                UPDATE subscription_invoice SET status = 'FAILED', attempt_count = 3, failure_code = 'DECLINED'
                WHERE invoice_id = ?
                """, closed);
        jdbc.update("""
                UPDATE subscription SET status = 'CANCELLED', failed_payment_count = 2 WHERE subscription_id = ?
                """, parent);
        List<String> before = snapshot(jdbc, parent);

        Flyway upgraded = migrations().target(MigrationVersion.fromVersion("75")).load();
        assertThat(upgraded.migrate().migrationsExecuted).isOne();
        upgraded.validate();

        assertThat(upgraded.info().current().getVersion().getVersion()).isEqualTo("75");
        assertThat(snapshot(jdbc, parent)).isEqualTo(before);
        assertThat(rows.attempts(open)).isZero();
        assertThat(rows.attempts(closed)).isZero();
        assertThat(upgraded.migrate().migrationsExecuted).isZero();
        assertThat(jdbc.update("""
                INSERT INTO subscription_invoice_attempt
                    (invoice_id,request_key,action,recorded_at,status_after,count_after)
                VALUES (?, 'paid-1', 'PAID', CURRENT_TIMESTAMP, 'PAID', 0)
                """, open)).isOne();
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO subscription_invoice_attempt
                    (invoice_id,request_key,action,recorded_at,status_after,count_after)
                VALUES (?, 'paid-1', 'PAID', CURRENT_TIMESTAMP, 'PAID', 0)
                """, open)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(rows.attempts(open)).isOne();
    }

    private static FluentConfiguration migrations() {
        return Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .configuration(Map.of("flyway.postgresql.transactional.lock", "false"));
    }

    private static List<String> snapshot(JdbcTemplate jdbc, UUID parent) {
        return jdbc.queryForList("""
                SELECT row_to_json(s)::text FROM subscription s WHERE subscription_id = ?
                UNION ALL
                SELECT row_to_json(i)::text FROM subscription_invoice i WHERE subscription_id = ?
                ORDER BY 1
                """, String.class, parent, parent);
    }
}

package com.atlas.schema;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.support.SharedPostgresContainer;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.yaml.snakeyaml.Yaml;

/**
 * scripts/db/rollback 스크립트가 이력 행을 지운 뒤 같은 jar가 기동 시 다시 적용되는지 고정한다.
 * 운영 application.yml 의 spring.flyway.out-of-order 가 꺼지면 V42 이후가 이미 적용된 DB에서 V41 재적용이 검증 오류로 막힌다(EXP-240).
 */
@Testcontainers
class FlywayRollbackReapplyIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.createEmpty();

    private static final UUID JOURNAL_ID = UUID.fromString("00000000-0000-0000-0000-000000000041");
    private static final UUID SELLER_ID = UUID.fromString("00000000-0000-0000-0000-000000000042");
    private static final UUID ORDER_ID = UUID.fromString("00000000-0000-0000-0000-000000000043");
    private static final UUID CHECKOUT_ID = UUID.fromString("00000000-0000-0000-0000-000000000044");


    @Test
    void everyRollbackScriptIsReappliedOnSameApplicationSettings() throws Exception {
        assertThat(applicationOutOfOrder()).as("spring.flyway.out-of-order").isTrue();
        DataSource dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        JdbcTemplate seedJdbc = new JdbcTemplate(dataSource);
        Flyway flyway = Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .outOfOrder(applicationOutOfOrder())
                .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                .load();
        flyway.migrate();
        seedLedgerRows(seedJdbc);

        List<String> versions = List.of("7", "10", "11", "39", "40", "41");
        for (String version : versions) {
            Path script = rollbackScript(version);
            try (Connection connection = dataSource.getConnection()) {
                ScriptUtils.executeSqlScript(connection, new FileSystemResource(script));
            }
        }
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        assertThat(jdbc.queryForList(
                "SELECT version FROM flyway_schema_history WHERE version IN ('7','10','11','39','40','41')", String.class))
                .isEmpty();
        assertThat(jdbc.queryForObject("SELECT to_regclass('settlement_entry_event') IS NULL", Boolean.class))
                .isTrue();

        flyway.migrate();

        assertThat(jdbc.queryForList(
                "SELECT version FROM flyway_schema_history WHERE success AND version IN ('7','10','11','39','40','41') ORDER BY installed_rank",
                String.class)).containsExactlyElementsOf(versions);
        assertThat(jdbc.queryForObject("SELECT to_regclass('settlement_entry_event') IS NOT NULL", Boolean.class))
                .isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_journal WHERE journal_id = ?", Integer.class, JOURNAL_ID))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT recorded_at FROM settlement_seller_allocation WHERE journal_id = ?", Timestamp.class, JOURNAL_ID))
                .isEqualTo(jdbc.queryForObject(
                        "SELECT recorded_at FROM settlement_journal WHERE journal_id = ?", Timestamp.class, JOURNAL_ID));
    }

    private static void seedLedgerRows(JdbcTemplate jdbc) {
        jdbc.update("INSERT INTO seller (seller_id) VALUES (?)", SELLER_ID);
        jdbc.update("""
                WITH journal AS (
                    INSERT INTO settlement_journal (journal_id, source_order_id, source_attempt_id, seller_id, currency,
                        gross_amount_won, recorded_at)
                    VALUES (?, gen_random_uuid(), gen_random_uuid(), ?, 'KRW', 2, now()) RETURNING journal_id
                )
                INSERT INTO settlement_entry (journal_id, account_code, entry_side, amount_won, recorded_at)
                SELECT journal_id, account, side, 1, now() FROM journal
                CROSS JOIN (VALUES ('PSP_CLEARING', 'DEBIT'), ('PLATFORM_FEE', 'CREDIT')) e(account, side)
                """, JOURNAL_ID, SELLER_ID);
        jdbc.update("""
                INSERT INTO buyer_checkout (checkout_id, buyer_ref, idempotency_key, state, total_won, created_at, updated_at)
                VALUES (?, 'seed', 'seed', 'RESERVED', 1, now(), now())
                """, CHECKOUT_ID);
        jdbc.update("""
                INSERT INTO purchase_order (order_id, seller_id, buyer_ref, state, checkout_expires_at, created_at, updated_at,
                    order_source, checkout_id)
                VALUES (?, ?, 'seed', 'RESERVED', now(), now(), now(), 'CART', ?)
                """, ORDER_ID, SELLER_ID, CHECKOUT_ID);
        jdbc.update("""
                INSERT INTO settlement_seller_allocation (journal_id, order_id, seller_id, amount_won, allocation_ordinal)
                VALUES (?, ?, ?, 1, 0)
                """, JOURNAL_ID, ORDER_ID, SELLER_ID);
    }

    private static Path rollbackScript(String version) throws Exception {
        try (var paths = Files.list(Path.of("../scripts/db/rollback"))) {
            return paths.filter(path -> path.getFileName().toString().startsWith("V" + version + "__undo_"))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("V" + version + " rollback 스크립트가 없다"));
        }
    }

    private static boolean applicationOutOfOrder() throws Exception {
        Path main = Path.of("src/main/resources/application.yml");
        try (InputStream in = Files.newInputStream(main)) {
            Object value = new Yaml().load(in);
            for (String key : List.of("spring", "flyway", "out-of-order")) {
                if (value instanceof Map<?, ?> map && map.containsKey(key)) {
                    value = map.get(key);
                } else {
                    throw new IllegalStateException("application.yml 에 spring.flyway.out-of-order 이 없다");
                }
            }
            return Boolean.parseBoolean(String.valueOf(value));
        }
    }
}

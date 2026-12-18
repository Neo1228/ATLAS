package com.atlas.schema;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.support.SharedPostgresContainer;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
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

    @Test
    void rolledBackMigrationIsReappliedOnSameApplicationSettings() throws Exception {
        assertThat(applicationOutOfOrder()).as("spring.flyway.out-of-order").isTrue();
        DataSource dataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway flyway = Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .outOfOrder(applicationOutOfOrder())
                .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                .load();
        flyway.migrate();

        try (Connection connection = dataSource.getConnection()) {
            ScriptUtils.executeSqlScript(connection,
                    new FileSystemResource(Path.of("../scripts/db/rollback/V41__undo_settlement_entry_event_outbox.sql")));
        }
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '41'", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT to_regclass('settlement_entry_event') IS NULL", Boolean.class))
                .isTrue();

        flyway.migrate();

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '41' AND success", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT to_regclass('settlement_entry_event') IS NOT NULL", Boolean.class))
                .isTrue();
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

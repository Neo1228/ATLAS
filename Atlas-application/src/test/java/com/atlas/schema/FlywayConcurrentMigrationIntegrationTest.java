package com.atlas.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.atlas.support.SharedPostgresContainer;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.yaml.snakeyaml.Yaml;

/**
 * 마이그레이션이 CREATE INDEX CONCURRENTLY 를 쓸 수 있는지 고정한다. Flyway 11 기본값(트랜잭션 advisory lock)에서는
 * migrate 내내 Flyway 자기 연결이 트랜잭션을 열어 두어, CONCURRENTLY 가 그 트랜잭션이 끝나기를 기다리며 영구 정지한다
 * (EXP-188 H11: 30초 뒤에도 virtualxid 대기). 그래서 운영 설정이 세션 lock 을 쓰도록 application.yml 에 둔다.
 * 이 시험은 운영 application.yml 의 값을 그대로 읽어 Flyway 에 적용하므로, 값이 사라지면 정지 대신 즉시 실패한다.
 */
@Testcontainers
class FlywayConcurrentMigrationIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.createEmpty();

    @Test
    void applicationYamlConfigurationLetsAConcurrentIndexMigrationFinish() throws Exception {
        boolean transactionalLock = applicationTransactionalLock();
        assertThat(transactionalLock).as("spring.flyway.postgresql.transactional-lock").isFalse();

        Flyway flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/concurrentlycheck")
                .configuration(Map.of("flyway.postgresql.transactional.lock", String.valueOf(transactionalLock)))
                .load();

        assertTimeoutPreemptively(Duration.ofSeconds(30), flyway::migrate);

        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        assertThat(jdbc.queryForObject(
                "SELECT indisvalid FROM pg_index WHERE indexrelid = 'concurrent_probe_a_idx'::regclass",
                Boolean.class)).isTrue();
        assertThat(jdbc.queryForList(
                "SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank", String.class))
                .containsExactly("1", "2");
    }

    private static boolean applicationTransactionalLock() throws Exception {
        // src/test/resources/application.yml 이 classpath 에서 먼저 잡히므로 운영 파일을 경로로 직접 읽는다.
        Path main = Path.of("src/main/resources/application.yml");
        try (InputStream in = Files.newInputStream(main)) {
            Object value = new Yaml().load(in);
            for (String key : List.of("spring", "flyway", "postgresql", "transactional-lock")) {
                if (value instanceof Map<?, ?> map && map.containsKey(key)) {
                    value = map.get(key);
                } else {
                    throw new IllegalStateException(
                            "application.yml 에 spring.flyway.postgresql.transactional-lock 이 없다");
                }
            }
            return Boolean.parseBoolean(String.valueOf(value));
        }
    }
}

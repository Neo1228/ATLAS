package com.atlas.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.flyway.autoconfigure.FlywayProperties;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 마이그레이션이 CREATE INDEX CONCURRENTLY 를 쓸 수 있는지 고정한다. Flyway 11 기본값(트랜잭션 advisory lock)에서는
 * migrate 내내 Flyway 자기 연결이 트랜잭션을 열어 두어, CONCURRENTLY 가 그 트랜잭션이 끝나기를 기다리며 영구 정지한다
 * (EXP-188 H11: 30초 뒤에도 virtualxid 대기). 그래서 운영 설정이 세션 lock 을 쓰도록 application.yml 에 둔다.
 * 이 시험은 운영 application.yml 의 값을 그대로 읽어 Flyway 에 적용하므로, 값이 사라지면 정지 대신 즉시 실패한다.
 */
@Testcontainers
class FlywayConcurrentMigrationIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.6");

    @Test
    void applicationYamlConfigurationLetsAConcurrentIndexMigrationFinish() throws Exception {
        FlywayProperties properties = applicationFlywayProperties();
        assertThat(properties.getPostgresql().getTransactionalLock())
                .as("spring.flyway.postgresql.transactional-lock").isFalse();

        Flyway flyway = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/concurrentlycheck")
                .configuration(Map.of("flyway.postgresql.transactional.lock",
                        String.valueOf(properties.getPostgresql().getTransactionalLock())))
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

    private static FlywayProperties applicationFlywayProperties() throws Exception {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml"));
        return new Binder(ConfigurationPropertySources.from(sources))
                .bind("spring.flyway", FlywayProperties.class)
                .orElseThrow(() -> new IllegalStateException("application.yml 에 spring.flyway 가 없다"));
    }
}

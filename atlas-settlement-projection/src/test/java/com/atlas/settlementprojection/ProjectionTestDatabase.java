package com.atlas.settlementprojection;

import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 테스트마다 새 스키마를 만들고 투영 migration 을 적용한다. */
final class ProjectionTestDatabase {
    private ProjectionTestDatabase() {
    }

    static DriverManagerDataSource migrated(PostgreSQLContainer postgres) {
        String schema = "projection_test_" + UUID.randomUUID().toString().replace("-", "");
        new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()))
                .execute("CREATE SCHEMA " + schema);
        String url = postgres.getJdbcUrl() + (postgres.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema=" + schema;
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                url, postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration").load().migrate();
        return dataSource;
    }
}

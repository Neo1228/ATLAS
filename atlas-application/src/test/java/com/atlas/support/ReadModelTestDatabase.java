package com.atlas.support;

import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 읽기 모델(정산 조회 투영, 상품 검색)의 별도 DB를 테스트마다 새 schema로 만들고 그 모델의 migration 위치를 적용한다.
 * 앱 DB의 migration({@code db/migration})과 이력이 섞이지 않는 것이 운영 구성과 같다.
 */
public final class ReadModelTestDatabase {
    private ReadModelTestDatabase() {
    }

    /** @param location 예: {@code classpath:db/settlement-projection} */
    public static DriverManagerDataSource migrated(PostgreSQLContainer postgres, String location) {
        String schema = "read_model_test_" + UUID.randomUUID().toString().replace("-", "");
        new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()))
                .execute("CREATE SCHEMA " + schema);
        String url = postgres.getJdbcUrl() + (postgres.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema=" + schema;
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                url, postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                .locations(location).configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                .load().migrate();
        return dataSource;
    }
}

package com.atlas.schema;

import com.atlas.support.SharedPostgresContainer;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 기준 스키마(V1__baseline.sql)를 Flyway로 빈 스키마에 적용한 최종 결과의 성질을 확인한다.
 * 이전 상태에서 올리는 업그레이드는 검증하지 않는다. 아직 배포하지 않아 올려야 할 데이터가 없다.
 */
@Testcontainers
class BaselineSchemaIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    private static JdbcTemplate jdbc;

    @BeforeAll
    static void migrateFreshSchema() {
        String schema = "final_schema_" + UUID.randomUUID().toString().replace("-", "");
        new JdbcTemplate(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()))
                .execute("CREATE SCHEMA " + schema);
        String url = POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema=" + schema;
        jdbc = new JdbcTemplate(new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword()));
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema)
                .defaultSchema(schema)
                .locations("classpath:db/migration")
                .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                .load()
                .migrate();
    }

    @Test
    void productMustHaveAPrimaryCategoryOfItsOwnSeller() {
        assertThat(jdbc.queryForObject("SELECT is_nullable FROM information_schema.columns "
                + "WHERE table_schema = current_schema() AND table_name = 'product' "
                + "AND column_name = 'primary_category_id'", String.class)).isEqualTo("NO");
        UUID seller = seller();
        UUID otherSeller = seller();
        UUID otherCategory = category(otherSeller, "OTHER", null);
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO product(product_id, seller_id, name, primary_category_id) VALUES (?, ?, ?, ?)",
                UUID.randomUUID(), seller, "Mismatched", otherCategory))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void categoryParentMustBelongToTheSameSellerAndCannotBeItself() {
        UUID sellerA = seller();
        UUID sellerB = seller();
        UUID rootA = category(sellerA, "ROOT", null);
        UUID rootB = category(sellerB, "ROOT", null);
        assertThat(category(sellerA, "CHILD", rootA)).isNotNull();

        assertThatThrownBy(() -> category(sellerA, "BAD", rootB))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(
                "UPDATE product_category SET parent_category_id = category_id WHERE category_id = ?", rootA))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void categoryAssignmentRejectsACategoryOfAnotherSeller() {
        UUID sellerA = seller();
        UUID sellerB = seller();
        UUID categoryA = category(sellerA, "A", null);
        UUID categoryB = category(sellerB, "B", null);
        UUID productA = product(sellerA, categoryA);
        UUID productB = product(sellerB, categoryB);
        UUID extraA = category(sellerA, "EXTRA", null);

        jdbc.update("INSERT INTO product_category_assignment(seller_id, product_id, category_id) VALUES (?, ?, ?)",
                sellerA, productA, extraA);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM product_category_assignment WHERE product_id = ?", Integer.class, productA))
                .isEqualTo(1);
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO product_category_assignment(seller_id, product_id, category_id) VALUES (?, ?, ?)",
                sellerB, productB, extraA)).isInstanceOf(DataIntegrityViolationException.class);
    }

    private UUID seller() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO seller(seller_id) VALUES (?)", id);
        return id;
    }

    private UUID category(UUID sellerId, String code, UUID parent) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO product_category(category_id, seller_id, code, name, parent_category_id) "
                + "VALUES (?, ?, ?, ?, ?)", id, sellerId, code, code, parent);
        return id;
    }

    private UUID product(UUID sellerId, UUID primaryCategory) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO product(product_id, seller_id, name, primary_category_id) VALUES (?, ?, ?, ?)",
                id, sellerId, "Product", primaryCategory);
        return id;
    }

}

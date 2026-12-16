package com.atlas.application.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.application.config.ConnectionPoolInventory;
import com.atlas.application.config.ConnectionPoolInventory.Pool;
import com.atlas.catalog.config.ProductSearchReadModelConfiguration;
import com.atlas.catalog.config.ProductSearchReadPoolConfiguration;
import com.atlas.order.repository.DatabaseReservationStatusRepository;
import com.atlas.settlement.config.SettlementProjectionConfiguration;
import com.atlas.support.SharedPostgresContainer;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 실제 모듈 조립체와 물리 풀의 생명주기를 대조한다. 운영 코드에 Hikari 타입을 추가하지 않는다. */
@Testcontainers
class PoolBudgetTopologyIntegrationTest {
    @Container
    static final PostgreSQLContainer DB = SharedPostgresContainer.create();
    @Container
    static final PostgreSQLContainer MODEL = SharedPostgresContainer.createEmpty();
    @Container
    static final PostgreSQLContainer SETTLEMENT = SharedPostgresContainer.createEmpty();

    @Test
    void sameRouteStillOwnsThreePoolsAndNoWrapperConsumesAnExtraConnection() throws Exception {
        String url = named(DB, "primary");
        MockEnvironment env = new MockEnvironment()
                .withProperty("spring.datasource.url", url)
                .withProperty("spring.datasource.username", DB.getUsername())
                .withProperty("spring.datasource.password", DB.getPassword())
                .withProperty("spring.datasource.hikari.maximum-pool-size", "1")
                .withProperty("atlas.order-inventory-reservation.enabled", "true")
                .withProperty("atlas.order-inventory-reservation.status-read.max-pool-size", "1")
                .withProperty("atlas.catalog.search-read-pool.enabled", "true")
                .withProperty("atlas.catalog.search-read-pool.routed-transactions", "search")
                .withProperty("atlas.catalog.search-read-pool.hikari.maximum-pool-size", "1")
                .withProperty("atlas.catalog.search-read-pool.hikari.connection-timeout", "500");
        HikariDataSource search;
        HikariDataSource status;
        try (HikariDataSource primary = new HikariDataSource();
             AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            primary.setJdbcUrl(url);
            primary.setUsername(DB.getUsername());
            primary.setPassword(DB.getPassword());
            primary.setMaximumPoolSize(1);
            primary.setConnectionTimeout(500);
            context.setEnvironment(env);
            context.register(ProductSearchReadPoolConfiguration.class);
            context.registerBean("dataSource", DataSource.class, () -> primary);
            context.refresh();
            var proxy = (LazyConnectionDataSourceProxy) context.getBean("dataSource");
            var router = (AbstractRoutingDataSource) proxy.getTargetDataSource();
            assertThat(router.getResolvedDataSources()).hasSize(2);
            search = (HikariDataSource) router.getResolvedDataSources().get("search");
            var repository = new DatabaseReservationStatusRepository(url, DB.getUsername(),
                    DB.getPassword(), 1, Duration.ofMillis(500));
            try {
                status = (HikariDataSource) ReflectionTestUtils.getField(repository, "dataSource");
                assertThat(ConnectionPoolInventory.active(env)).extracting(Pool::max).containsExactly(1L, 1L, 1L);
                try (Connection first = primary.getConnection(); Connection second = status.getConnection();
                        Connection third = search.getConnection()) {
                    assertThat(pid(first)).isNotIn(pid(second), pid(third));
                    assertThat(pid(second)).isNotEqualTo(pid(third));
                    assertThat(status.getHikariPoolMXBean().getActiveConnections()).isEqualTo(1);
                    assertThatThrownBy(status::getConnection).isInstanceOf(SQLTransientConnectionException.class);
                    assertThat(search.getHikariPoolMXBean().getTotalConnections()).isEqualTo(1);
                }
                assertThat(status.getHikariPoolMXBean().getActiveConnections()).isZero();
                assertThat(primary.getHikariPoolMXBean().getActiveConnections()).isZero();
                assertThat(search.getHikariPoolMXBean().getActiveConnections()).isZero();
            } finally {
                repository.destroy();
            }
        }
        assertThat(search.isClosed()).isTrue();
        assertThat(status.isClosed()).isTrue();
    }

    @Test
    void modelAndProjectionCreateAndReleaseTheirOwnDatabasePools() throws Exception {
        var catalog = new ProductSearchReadModelConfiguration();
        var settlement = new SettlementProjectionConfiguration();
        MockEnvironment env = new MockEnvironment()
                .withProperty("atlas.catalog.search-read-model.enabled", "true")
                .withProperty("atlas.catalog.search-read-model.datasource.hikari.maximum-pool-size", "2")
                .withProperty("atlas.settlement.projection.enabled", "true")
                .withProperty("atlas.settlement.projection.datasource.hikari.maximum-pool-size", "3");
        HikariDataSource read;
        HikariDataSource projection;
        try {
            catalog.productSearchRepository(env, "postgres", "", named(MODEL, "catalog-model"),
                    MODEL.getUsername(), MODEL.getPassword());
            settlement.settlementProjectionRepository(env, named(SETTLEMENT, "settlement-projection"),
                    SETTLEMENT.getUsername(), SETTLEMENT.getPassword());
            read = (HikariDataSource) ReflectionTestUtils.getField(catalog, "readModelDataSource");
            projection = (HikariDataSource) ReflectionTestUtils.getField(settlement, "projectionDataSource");
            assertThat(ConnectionPoolInventory.active(env)).extracting(Pool::max).containsExactly(
                    10L, (long) read.getMaximumPoolSize(), (long) projection.getMaximumPoolSize());
            try (Connection first = read.getConnection(); Connection second = projection.getConnection()) {
                assertThat(first.getCatalog()).isEqualTo(MODEL.getDatabaseName());
                assertThat(second.getCatalog()).isEqualTo(SETTLEMENT.getDatabaseName());
                assertThat(first.getCatalog()).isNotEqualTo(second.getCatalog());
            }
        } finally {
            try {
                catalog.destroy();
            } finally {
                settlement.destroy();
            }
        }
        assertThat(read.isClosed()).isTrue();
        assertThat(projection.isClosed()).isTrue();
    }

    private static String named(PostgreSQLContainer db, String applicationName) {
        String url = db.getJdbcUrl();
        return url + (url.contains("?") ? "&" : "?") + "ApplicationName=" + applicationName;
    }

    private static int pid(Connection connection) throws Exception {
        try (var statement = connection.createStatement();
                var result = statement.executeQuery("SELECT pg_backend_pid()")) {
            result.next();
            return result.getInt(1);
        }
    }
}

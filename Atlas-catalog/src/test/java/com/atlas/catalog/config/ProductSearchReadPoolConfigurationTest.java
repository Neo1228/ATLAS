package com.atlas.catalog.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeanWrapperImpl;
import org.springframework.beans.factory.config.DestructionAwareBeanPostProcessor;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class ProductSearchReadPoolConfigurationTest {
    private static final String SEARCH_TX = "catalog-search-tx";

    private final DataSource app = mock(DataSource.class);

    @AfterEach
    void clearTransaction() {
        TransactionSynchronizationManager.setCurrentTransactionName(null);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
    }

    @Test
    void leavesTheAppDataSourceAloneWhenDisabled() {
        MockEnvironment environment = new MockEnvironment();

        Object bean = processor(environment).postProcessAfterInitialization(app, "dataSource");

        assertThat(bean).isSameAs(app);
    }

    @Test
    void ignoresDataSourcesThatAreNotTheAppDataSource() {
        DataSource other = mock(DataSource.class);

        Object bean = processor(enabled()).postProcessAfterInitialization(other, "someOtherDataSource");

        assertThat(bean).isSameAs(other);
    }

    @Test
    void routesOnlyTheReadOnlySearchTransactionToTheSearchPool() throws Exception {
        DestructionAwareBeanPostProcessor processor = processor(enabled());
        Connection appConnection = mock(Connection.class);
        when(app.getConnection()).thenReturn(appConnection);
        DataSource routed = (DataSource) processor.postProcessAfterInitialization(app, "dataSource");
        assertThat(routed).isInstanceOf(LazyConnectionDataSourceProxy.class);

        // 쓰기 transaction: 앱 풀
        TransactionSynchronizationManager.setCurrentTransactionName(SEARCH_TX);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
        routed.getConnection().createStatement();
        verify(app).getConnection();

        // 다른 읽기 전용 transaction: 앱 풀
        TransactionSynchronizationManager.setCurrentTransactionName("catalog-get-tx");
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
        routed.getConnection().createStatement();

        // 이름 없는 transaction: 앱 풀
        TransactionSynchronizationManager.setCurrentTransactionName(null);
        routed.getConnection().createStatement();

        // 읽기 전용 검색 transaction: 검색 풀(127.0.0.1:1 은 열려 있지 않아 연결이 실패한다, 앱 풀은 더 호출되지 않는다)
        TransactionSynchronizationManager.setCurrentTransactionName(SEARCH_TX);
        assertThatThrownBy(() -> routed.getConnection().createStatement()).isInstanceOf(SQLException.class);
        verify(app, times(3)).getConnection();
        processor.postProcessBeforeDestruction(routed, "dataSource");
    }

    @Test
    void reportsNoSearchPoolCallsWhenTheSearchTransactionNameIsNotConfigured() throws Exception {
        MockEnvironment environment = enabled().withProperty(
                "atlas.catalog.search-read-pool.routed-transactions", "other-tx");
        Connection appConnection = mock(Connection.class);
        when(app.getConnection()).thenReturn(appConnection);
        DataSource routed = (DataSource) processor(environment).postProcessAfterInitialization(app, "dataSource");

        TransactionSynchronizationManager.setCurrentTransactionName(SEARCH_TX);
        TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
        routed.getConnection().createStatement();

        verify(app).getConnection();
    }

    @Test
    void emptyUrlSharesOnlyTheRouteAndExplicitUrlOwnsItsRoute() {
        String primaryUrl = "jdbc:postgresql://127.0.0.1:1/source";
        String replicaUrl = "jdbc:postgresql://127.0.0.1:1/replica";
        for (String url : new String[] {"", "  ", replicaUrl}) {
            var processor = processor(enabled().withProperty("spring.datasource.url", primaryUrl)
                    .withProperty("atlas.catalog.search-read-pool.url", url));
            var proxy = (LazyConnectionDataSourceProxy) processor.postProcessAfterInitialization(app, "dataSource");
            var router = (ProductSearchReadPoolConfiguration.SearchRoutingDataSource) proxy.getTargetDataSource();
            DataSource search = router.getResolvedDataSources().get("search");
            assertThat(router.getResolvedDataSources()).hasSize(2).containsEntry("app", app);
            assertThat(search).isNotSameAs(app);
            var properties = new BeanWrapperImpl(search);
            assertThat(properties.getPropertyValue("jdbcUrl")).isEqualTo(url.isBlank() ? primaryUrl : replicaUrl);
            assertThat(properties.getPropertyValue("maximumPoolSize")).isEqualTo(2);
            processor.postProcessBeforeDestruction(proxy, "dataSource");
            assertThat(properties.getPropertyValue("closed")).isEqualTo(true);
        }
    }

    private static DestructionAwareBeanPostProcessor processor(MockEnvironment environment) {
        return ProductSearchReadPoolConfiguration.productSearchReadPoolPostProcessor(environment);
    }

    /** 검색 풀 서버는 열려 있지 않은 포트라 풀이 연결을 못 잡고 곧바로 실패한다. */
    private static MockEnvironment enabled() {
        return new MockEnvironment()
                .withProperty("atlas.catalog.search-read-pool.enabled", "true")
                .withProperty("atlas.catalog.search-read-pool.routed-transactions", SEARCH_TX)
                .withProperty("atlas.catalog.search-read-pool.url", "jdbc:postgresql://127.0.0.1:1/atlas")
                .withProperty("atlas.catalog.search-read-pool.username", "atlas")
                .withProperty("atlas.catalog.search-read-pool.password", "atlas")
                .withProperty("atlas.catalog.search-read-pool.hikari.maximum-pool-size", "2")
                .withProperty("atlas.catalog.search-read-pool.hikari.connection-timeout", "250");
    }
}

package com.atlas.catalog.config;

import java.sql.Connection;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.beans.factory.config.DestructionAwareBeanPostProcessor;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 상품 검색 질의 전용 읽기 풀(EXP-190, #1259). {@code atlas.catalog.search-read-pool.enabled=true}일 때만 켜지고 기본은 꺼짐이다.
 *
 * <p>쓰기와 같은 Hikari pool에서 검색이 연결을 다 쓰면 쓰기 API가 연결 대기에서 막힌다(A, 쓰기 p95 4.3~4.7 s). 켜면 앱 DB
 * DataSource를 {@link LazyConnectionDataSourceProxy}로 감싸고, 읽기 전용 transaction 중 이름이 {@code routed-transactions}에
 * 있는 것(기본 {@code ProductServiceImpl.searchProducts})만 검색 풀로 보낸다. 다른 읽기 전용 transaction은 쓰기 풀을 그대로 쓴다.
 * 연결은 첫 문장을 실행할 때 잡으므로 그 시점에는 transaction 이름과 읽기 전용 표시가 정해져 있다.
 *
 * <p>검색 풀의 서버는 {@code url}로 정한다. 비어 있으면 앱 DB와 같은 서버(풀만 분리, Azure Bulkhead 패턴의 연결 풀 분리)이고,
 * 값이 있으면 그 서버(PostgreSQL streaming replica 같은 읽기 전용 복제본)다. replica를 가리키면 검색 결과는 복제 지연만큼
 * 늦게 반영되고, 검색 transaction 안의 모든 읽기가 replica에서 실행된다. 풀 크기와 연결 대기는 {@code hikari.*}로 받는다.
 */
@Configuration(proxyBeanMethods = false)
public class ProductSearchReadPoolConfiguration {
    private static final String PREFIX = "atlas.catalog.search-read-pool";
    private static final String APP_DATASOURCE_BEAN = "dataSource";
    private static final String SEARCH_KEY = "search";
    private static final String APP_KEY = "app";

    @Bean
    static DestructionAwareBeanPostProcessor productSearchReadPoolPostProcessor(Environment environment) {
        return new DestructionAwareBeanPostProcessor() {
            private DataSource searchPool;

            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (!environment.getProperty(PREFIX + ".enabled", Boolean.class, false)
                        || !APP_DATASOURCE_BEAN.equals(beanName) || !(bean instanceof DataSource appDataSource)) {
                    return bean;
                }
                searchPool = searchPool(environment);
                Set<String> routed = new HashSet<>(Arrays.asList(environment.getProperty(
                        PREFIX + ".routed-transactions",
                        "com.atlas.catalog.service.impl.ProductServiceImpl.searchProducts").split(",")));
                LazyConnectionDataSourceProxy proxy = new LazyConnectionDataSourceProxy(
                        new SearchRoutingDataSource(appDataSource, searchPool, routed));
                // 기본값을 알려 주지 않으면 프록시가 첫 getConnection 에서 연결 하나를 잡아 확인한다(어느 풀이 잡힐지 정할 수 없다).
                // Hikari 기본값과 PostgreSQL 기본 격리 수준이다.
                proxy.setDefaultAutoCommit(true);
                proxy.setDefaultTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
                return proxy;
            }

            @Override
            public void postProcessBeforeDestruction(Object bean, String beanName) {
                if (searchPool instanceof AutoCloseable closeable && APP_DATASOURCE_BEAN.equals(beanName)) {
                    try {
                        closeable.close();
                    } catch (Exception exception) {
                        throw new IllegalStateException("Closing the search read pool failed", exception);
                    }
                }
            }
        };
    }

    private static DataSource searchPool(Environment environment) {
        String url = environment.getProperty(PREFIX + ".url", "");
        if (url.isBlank()) url = environment.getProperty("spring.datasource.url", "");
        String username = environment.getProperty(PREFIX + ".username", "");
        if (username.isBlank()) username = environment.getProperty("spring.datasource.username", "");
        String password = environment.getProperty(PREFIX + ".password", "");
        if (password.isBlank()) password = environment.getProperty("spring.datasource.password", "");
        DataSource pool = DataSourceBuilder.create().url(url).username(username).password(password).build();
        Binder.get(environment).bind(PREFIX + ".hikari", Bindable.ofInstance(pool));
        return pool;
    }

    /** 읽기 전용이고 이름이 허용 목록에 있는 transaction만 검색 풀로 보낸다. 그 밖에는 앱 DB 풀이다. */
    static final class SearchRoutingDataSource extends AbstractRoutingDataSource {
        private final Set<String> routedTransactions;

        SearchRoutingDataSource(DataSource appDataSource, DataSource searchPool, Set<String> routedTransactions) {
            this.routedTransactions = routedTransactions;
            setTargetDataSources(Map.<Object, Object>of(APP_KEY, appDataSource, SEARCH_KEY, searchPool));
            setDefaultTargetDataSource(appDataSource);
            afterPropertiesSet();
        }

        @Override
        protected Object determineCurrentLookupKey() {
            String name = TransactionSynchronizationManager.getCurrentTransactionName();
            boolean search = TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                    && name != null && routedTransactions.contains(name);
            return search ? SEARCH_KEY : APP_KEY;
        }
    }
}

package com.atlas.catalog.config;

import com.atlas.catalog.repository.OpenSearchProductSearchRepository;
import com.atlas.catalog.repository.PostgresProductSearchRepository;
import com.atlas.catalog.repository.ProductSearchRepository;
import java.util.Map;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * 상품 검색 read model의 저장소 조립(ADR-0168). {@code atlas.catalog.search-read-model.enabled=true}인 JVM에서만 켜지고,
 * 후보는 {@code store}로 고른다: {@code postgres}(별도 PostgreSQL 투영, 기본) 또는 {@code opensearch}(검색 엔진).
 *
 * <p>read model PostgreSQL은 앱 DB와 다른 서버이므로 DataSource를 bean으로 만들지 않고 이 클래스가 직접 들고 있는다. DataSource나
 * JdbcTemplate을 bean으로 만들면 앱 DB의 자동구성(DataSource, JdbcTemplate, 트랜잭션 관리자)이 꺼지거나 다른 저장소가 엉뚱한 DB를
 * 받는다({@code Atlas-inventory-location}처럼 DB가 분리된 서비스와 달리 같은 JVM에 앱 DB가 이미 있다). schema는
 * {@code db/catalog-search} 위치의 별도 Flyway 이력으로 관리한다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "atlas.catalog.search-read-model.enabled", havingValue = "true")
public class ProductSearchReadModelConfiguration implements DisposableBean {
    private static final String PROPERTY_PREFIX = "atlas.catalog.search-read-model";
    private static final String MIGRATION_LOCATION = "classpath:db/catalog-search";

    private DataSource readModelDataSource;

    @Bean
    public ProductSearchRepository productSearchRepository(Environment environment,
            @Value("${atlas.catalog.search-read-model.store:postgres}") String store,
            @Value("${atlas.catalog.search-read-model.opensearch.url:http://localhost:9200}") String openSearchUrl,
            @Value("${atlas.catalog.search-read-model.datasource.url:}") String url,
            @Value("${atlas.catalog.search-read-model.datasource.username:}") String username,
            @Value("${atlas.catalog.search-read-model.datasource.password:}") String password) {
        return switch (store) {
            case "postgres" -> {
                readModelDataSource = DataSourceBuilder.create().url(url).username(username).password(password).build();
                // 풀 크기와 연결 대기 같은 풀 설정은 datasource.hikari.* 로 받는다(Boot의 spring.datasource.hikari 와 같은 이름).
                Binder.get(environment).bind(PROPERTY_PREFIX + ".datasource.hikari", Bindable.ofInstance(readModelDataSource));
                Flyway.configure().dataSource(readModelDataSource).locations(MIGRATION_LOCATION)
                        .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                        .load().migrate();
                yield new PostgresProductSearchRepository(readModelDataSource);
            }
            case "opensearch" -> new OpenSearchProductSearchRepository(openSearchUrl);
            default -> throw new IllegalStateException("Unsupported search read model store " + store);
        };
    }

    @Override
    public void destroy() throws Exception {
        if (readModelDataSource instanceof AutoCloseable closeable) closeable.close();
    }
}

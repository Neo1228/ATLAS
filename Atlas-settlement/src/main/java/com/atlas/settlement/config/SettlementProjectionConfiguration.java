package com.atlas.settlement.config;

import com.atlas.settlement.repository.SettlementProjectionRepository;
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
 * 정산 조회 투영 저장소의 조립(ADR-0167). {@code atlas.settlement.projection.enabled=true}인 JVM에서만 켜진다.
 *
 * <p>투영 PostgreSQL은 앱 DB와 다른 서버이므로 DataSource를 bean으로 만들지 않고 이 클래스가 직접 들고 있는다. DataSource나
 * JdbcTemplate을 bean으로 만들면 앱 DB의 자동구성(DataSource, JdbcTemplate, 트랜잭션 관리자)이 꺼지거나 다른 저장소가 엉뚱한 DB를
 * 받는다. schema는 {@code db/settlement-projection} 위치의 별도 Flyway 이력으로 관리해 앱 DB의 migration 번호와 섞이지 않는다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "atlas.settlement.projection.enabled", havingValue = "true")
public class SettlementProjectionConfiguration implements DisposableBean {
    private static final String PROPERTY_PREFIX = "atlas.settlement.projection.datasource";

    private DataSource projectionDataSource;

    @Bean
    public SettlementProjectionRepository settlementProjectionRepository(Environment environment,
            @Value("${atlas.settlement.projection.datasource.url:}") String url,
            @Value("${atlas.settlement.projection.datasource.username:}") String username,
            @Value("${atlas.settlement.projection.datasource.password:}") String password) {
        projectionDataSource = DataSourceBuilder.create().url(url).username(username).password(password).build();
        // 풀 크기와 연결 대기 같은 풀 설정은 datasource.hikari.* 로 받는다(Boot의 spring.datasource.hikari 와 같은 이름).
        Binder.get(environment).bind(PROPERTY_PREFIX + ".hikari", Bindable.ofInstance(projectionDataSource));
        Flyway.configure().dataSource(projectionDataSource).locations("classpath:db/settlement-projection")
                .configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                .load().migrate();
        return new SettlementProjectionRepository(projectionDataSource);
    }

    @Override
    public void destroy() throws Exception {
        if (projectionDataSource instanceof AutoCloseable closeable) closeable.close();
    }
}

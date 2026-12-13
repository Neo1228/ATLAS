package com.atlas.application.config;

import com.atlas.application.security.ServiceTokenAuthorization;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 읽기 모델 JVM의 내부 API를 여는 서비스 토큰 검사기. 기능을 켠 JVM에서만 만들어지고, 기능이 꺼져 검사기가 없으면
 * {@link ApiSecurityConfiguration}이 해당 경로를 아예 닫는다.
 */
@Configuration(proxyBeanMethods = false)
public class ReadModelServiceTokenConfiguration {
    @Bean
    @ConditionalOnProperty(name = "atlas.settlement.projection.enabled", havingValue = "true")
    public ServiceTokenAuthorization settlementProjectionTokenAuthorization(
            @Value("${atlas.settlement.projection.service-token:}") String token) {
        return new ServiceTokenAuthorization(token, "ATLAS_SETTLEMENT_PROJECTION_SERVICE_TOKEN");
    }

    /** 검색 전용 역할({@code search-only=true})은 재색인 트리거를 열 이유가 없어 검사기를 만들지 않고, 그러면 경로가 닫힌다. */
    @Bean
    @ConditionalOnExpression("${atlas.catalog.search-read-model.enabled:false} and !${atlas.catalog.search-read-model.search-only:false}")
    public ServiceTokenAuthorization productSearchReadModelTokenAuthorization(
            @Value("${atlas.catalog.search-read-model.service-token:}") String token) {
        return new ServiceTokenAuthorization(token, "ATLAS_CATALOG_SEARCH_READ_MODEL_SERVICE_TOKEN");
    }
}

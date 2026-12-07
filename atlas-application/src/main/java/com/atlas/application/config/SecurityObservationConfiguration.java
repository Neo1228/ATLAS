package com.atlas.application.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.observation.SecurityObservationSettings;

/**
 * 보안 필터 체인 관측을 요청 단위로 만들지 않는다.
 *
 * <p>기본값은 요청마다 필터별 observation과 Micrometer counter를 생성한다. EXP-148 clean 2×2에서
 * {@code Counter.builder}·{@code MeterRegistry.getOrCreateMeter}가 요청 스레드 상위 leaf로 잡혔고,
 * 2,000/s에서 앱 CPU 296.6%의 일부를 차지했다. 필터 체인 요청 관측은 항상 끈다.
 * 인증·인가 관측은 기본으로 유지하고, A/B용
 * {@code atlas.observability.security.authn-authorization-observations-enabled=false}에서만 함께 끈다.
 */
@Configuration(proxyBeanMethods = false)
public class SecurityObservationConfiguration {
    private static final Logger LOGGER = LoggerFactory.getLogger(SecurityObservationConfiguration.class);
    private final boolean observeAuthenticationAndAuthorization;

    public SecurityObservationConfiguration(
            @Value("${atlas.observability.security.authn-authorization-observations-enabled:true}")
            boolean observeAuthenticationAndAuthorization) {
        this.observeAuthenticationAndAuthorization = observeAuthenticationAndAuthorization;
        LOGGER.info("security authn/authz observations enabled={}", observeAuthenticationAndAuthorization);
    }

    @Bean
    SecurityObservationSettings securityObservationSettings() {
        var builder = SecurityObservationSettings.withDefaults();
        if (!observeAuthenticationAndAuthorization) {
            builder.shouldObserveAuthentications(false).shouldObserveAuthorizations(false);
        }
        return builder.build();
    }
}

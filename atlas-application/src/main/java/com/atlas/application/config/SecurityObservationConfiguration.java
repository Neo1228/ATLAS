package com.atlas.application.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.observation.SecurityObservationSettings;

/**
 * 보안 필터 체인 관측을 요청 단위로 만들지 않는다.
 *
 * <p>기본값은 요청마다 필터별 observation과 Micrometer counter를 생성한다. EXP-148 clean 2×2에서
 * {@code Counter.builder}·{@code MeterRegistry.getOrCreateMeter}가 요청 스레드 상위 leaf로 잡혔고,
 * 2,000/s에서 앱 CPU 296.6%의 일부를 차지했다. 인증·인가 관측은 유지하고 필터 체인 요청 관측만 끈다.
 */
@Configuration(proxyBeanMethods = false)
public class SecurityObservationConfiguration {

    @Bean
    SecurityObservationSettings securityObservationSettings() {
        return SecurityObservationSettings.withDefaults().build();
    }
}

package com.atlas.application.config;

import com.atlas.order.service.ExpirySweepLockStatistics;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 만료 sweep advisory lock의 획득·skip 횟수를 프로세스 로컬 gauge로 노출한다. */
@Configuration
public class ExpirySweepLockMetricsConfiguration {

    @Bean
    MeterBinder expirySweepLockMetrics(ExpirySweepLockStatistics locks) {
        return registry -> {
            Gauge.builder("atlas.expiry.sweep.lock", locks, ExpirySweepLockStatistics::acquiredCount)
                    .tag("result", "acquired")
                    .description("transaction advisory lock을 얻어 sweep을 실행한 횟수")
                    .register(registry);
            Gauge.builder("atlas.expiry.sweep.lock", locks, ExpirySweepLockStatistics::skippedCount)
                    .tag("result", "skipped")
                    .description("다른 인스턴스가 advisory lock을 보유해 이번 tick을 건너뛴 횟수")
                    .register(registry);
        };
    }
}

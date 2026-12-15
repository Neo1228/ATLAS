package com.atlas.application.service;

import com.atlas.ad.service.AdServingService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 만료된 광고 입찰 예약을 회수한다. 예약량이 만료 뒤에도 남아 다음 입찰을 막지 않게 한다. */
@Component
@ConditionalOnProperty(name = "atlas.scheduling.enabled", havingValue = "true", matchIfMissing = true)
public class AdExpiryScheduler {
    private static final Logger LOGGER = LoggerFactory.getLogger(AdExpiryScheduler.class);

    private final AdServingService serving;
    private final Counter expired;

    public AdExpiryScheduler(AdServingService serving, MeterRegistry registry) {
        this.serving = serving;
        this.expired = Counter.builder("atlas.ad.expiry.failed")
                .description("만료 스케줄러 실행 실패 횟수").register(registry);
    }

    @Scheduled(fixedDelayString = "${atlas.ad.expiry-interval-millis:30000}",
            initialDelayString = "${atlas.ad.expiry-initial-delay-millis:15000}")
    public void expire() {
        try {
            serving.expireDue();
        } catch (RuntimeException exception) {
            expired.increment();
            LOGGER.warn("광고 입찰 예약 만료 회수 실패", exception);
        }
    }
}

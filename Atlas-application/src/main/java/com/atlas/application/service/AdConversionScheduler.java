package com.atlas.application.service;

import com.atlas.ad.service.AdServingService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 광고 클릭 token과 PAID 주문 항목을 대조해 누락된 전환을 서버에서 기록한다. */
@Component
@ConditionalOnProperty(name = "atlas.scheduling.enabled", havingValue = "true", matchIfMissing = true)
public class AdConversionScheduler {
    private static final Logger LOGGER = LoggerFactory.getLogger(AdConversionScheduler.class);

    private final AdServingService serving;
    private final Counter failed;
    private final Counter adjustmentFailed;

    public AdConversionScheduler(AdServingService serving, MeterRegistry registry) {
        this.serving = serving;
        this.failed = Counter.builder("atlas.ad.conversion.reconcile.failed")
                .description("전환 reconciliation 스케줄러 실행 실패 횟수").register(registry);
        this.adjustmentFailed = Counter.builder("atlas.ad.conversion.adjustment.failed")
                .description("전환 보정 reconciliation 스케줄러 실행 실패 횟수").register(registry);
    }

    @Scheduled(fixedDelayString = "${atlas.ad.conversion-reconcile-interval-millis:30000}",
            initialDelayString = "${atlas.ad.conversion-initial-delay-millis:15000}")
    public void reconcile() {
        try {
            serving.reconcileConversions();
        } catch (RuntimeException exception) {
            failed.increment();
            LOGGER.warn("광고 전환 reconciliation 실패", exception);
        }
        try {
            serving.reconcileConversionAdjustments();
        } catch (RuntimeException exception) {
            adjustmentFailed.increment();
            LOGGER.warn("광고 전환 보정 reconciliation 실패", exception);
        }
    }
}

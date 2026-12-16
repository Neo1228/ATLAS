package com.atlas.application.service;

import com.atlas.ad.dto.response.AdResponse;
import com.atlas.ad.service.AdDailyCloseService;
import com.atlas.ad.service.AdServingService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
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
    private final Clock clock;
    private final AdDailyCloseService dailyClose;
    private final Counter failed;
    private final Counter adjustmentFailed;
    private final Counter snapshotFailed;

    public AdConversionScheduler(AdServingService serving, AdDailyCloseService dailyClose,
            MeterRegistry registry, Clock clock) {
        this.dailyClose = dailyClose;
        this.clock = clock;
        this.serving = serving;
        this.failed = Counter.builder("atlas.ad.conversion.reconcile.failed")
                .description("전환 reconciliation 스케줄러 실행 실패 횟수").register(registry);
        this.adjustmentFailed = Counter.builder("atlas.ad.conversion.adjustment.failed")
                .description("전환 보정 reconciliation 스케줄러 실행 실패 횟수").register(registry);
        this.snapshotFailed = Counter.builder("atlas.ad.conversion.snapshot.failed")
                .description("전환 일별 스냅숏 캡처 스케줄러 실행 실패 횟수").register(registry);
    }

    @Scheduled(fixedDelayString = "${atlas.ad.conversion-reconcile-interval-millis:30000}",
            initialDelayString = "${atlas.ad.conversion-initial-delay-millis:15000}")
    public void reconcile() {
        LocalDate through = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).minusDays(1);
        AdResponse.CloseReport report;
        try {
            report = serving.reconcileForClose();
        } catch (RuntimeException failure) {
            failed.increment();
            LOGGER.warn("광고 전환 대조 결과 조회 실패 failureType={}", failure.getClass().getSimpleName());
            return;
        }
        for (AdResponse.CloseStage stage : report.stages()) {
            if (stage.failed() == 0) continue;
            if ("conversion".equals(stage.stage())) failed.increment(stage.failed());
            // 보정 개별 실패는 서비스에서 이미 같은 지표로 기록한다.
            if ("adjustment".equals(stage.stage()) && stage.campaignId() == null) adjustmentFailed.increment();
        }
        if (report.globalFailure()) return;
        try {
            dailyClose.closeDueThrough(through, report);
        } catch (RuntimeException failure) {
            snapshotFailed.increment();
            LOGGER.warn("광고 전환 일별 마감 실패 through={} failureType={}", through, failure.getClass().getSimpleName());
        }
    }
}

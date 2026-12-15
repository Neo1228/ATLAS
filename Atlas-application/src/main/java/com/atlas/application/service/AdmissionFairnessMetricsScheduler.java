package com.atlas.application.service;

import com.atlas.application.persistence.projection.AdmissionFairnessSnapshot;
import com.atlas.application.repository.AdmissionFairnessMetricsRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 핫 SKU admission의 buyer-turn 공정성 요약 gauge. seller·sku·buyer tag는 쓰지 않는다(ADR-0132). */
@Component
@ConditionalOnProperty(name = "atlas.admission.fairness-metrics.enabled", havingValue = "true")
public class AdmissionFairnessMetricsScheduler {
    private static final Logger LOGGER = LoggerFactory.getLogger(AdmissionFairnessMetricsScheduler.class);
    private final AdmissionFairnessMetricsRepository repository;
    private final AtomicReference<AdmissionFairnessSnapshot> latest =
            new AtomicReference<>(new AdmissionFairnessSnapshot(1.0, 0.0, 0.0));

    public AdmissionFairnessMetricsScheduler(AdmissionFairnessMetricsRepository repository, MeterRegistry meters) {
        this.repository = Objects.requireNonNull(repository);
        Gauge.builder("atlas.admission.fairness.jain", latest, ref -> ref.get().worstJainIndex())
                .description("Worst per-SKU Jain index over the last 10 minutes; 1 is equal")
                .register(meters);
        Gauge.builder("atlas.admission.fairness.repeat_share", latest, ref -> ref.get().maxRepeatShare())
                .description("Largest share of buyers with at least two grants in one SKU window")
                .register(meters);
        Gauge.builder("atlas.admission.fairness.waiter_expired_ratio", latest,
                        ref -> ref.get().waiterExpiredRatio())
                .description("Share of hot SKU tickets created in the window that expired without a slot")
                .register(meters);
    }

    @Scheduled(initialDelayString = "${atlas.admission.fairness-metrics.initial-delay:PT30S}",
            fixedDelayString = "${atlas.admission.fairness-metrics.poll-interval:PT1M}")
    public void refresh() {
        try {
            latest.set(repository.snapshot());
        } catch (RuntimeException failure) {
            LOGGER.warn("Admission fairness metrics refresh failed; failureType={}",
                    failure.getClass().getSimpleName());
        }
    }
}

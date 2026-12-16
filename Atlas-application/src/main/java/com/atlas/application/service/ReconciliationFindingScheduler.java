package com.atlas.application.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 옵트인 원장 드리프트 scanner. provider를 호출하지 않고 DB만 읽는다. */
@Component
@ConditionalOnProperty(name = "atlas.reconciliation.scanner.enabled", havingValue = "true")
public class ReconciliationFindingScheduler {
    private static final Logger LOGGER = LoggerFactory.getLogger(ReconciliationFindingScheduler.class);
    private final ReconciliationFindingService findings;

    public ReconciliationFindingScheduler(ReconciliationFindingService findings) {
        this.findings = findings;
    }

    @Scheduled(initialDelayString = "${atlas.reconciliation.scanner.initial-delay:PT1M}",
            fixedDelayString = "${atlas.reconciliation.scanner.poll-interval:PT5M}",
            scheduler = "reconciliationScannerTaskScheduler")
    public void scan() {
        try {
            int found = findings.scan();
            if (found > 0) {
                LOGGER.warn("Reconciliation scan found {} drift rows", found);
            }
        } catch (RuntimeException failure) {
            LOGGER.warn("Reconciliation scan failed; failureType={}", failure.getClass().getSimpleName());
        }
    }
}

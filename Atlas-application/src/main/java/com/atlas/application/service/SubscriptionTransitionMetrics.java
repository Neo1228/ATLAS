package com.atlas.application.service;

import com.atlas.order.service.SubscriptionTransitionObserver;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
class SubscriptionTransitionMetrics implements SubscriptionTransitionObserver {
    private final MeterRegistry meters;

    SubscriptionTransitionMetrics(MeterRegistry meters) {
        this.meters = meters;
    }

    @Override
    public void parentAcquired(long elapsedNanos) {
        meters.timer("atlas.subscription.parent.acquire").record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    @Override
    public void transition(String operation, String outcome) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                String result = switch (status) {
                    case STATUS_COMMITTED -> outcome;
                    case STATUS_ROLLED_BACK -> "rollback";
                    default -> "unknown";
                };
                meters.counter("atlas.subscription.transition", "operation", operation, "outcome", result).increment();
            }
        });
    }

    @Override
    public void mismatch() {
        meters.counter("atlas.subscription.dunning.mismatch").increment();
    }
}

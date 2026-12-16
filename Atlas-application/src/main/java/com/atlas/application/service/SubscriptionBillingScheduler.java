package com.atlas.application.service;

import com.atlas.order.service.SubscriptionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** due subscription invoice 생성. provider auto-charge는 후속이며 이 worker는 DB invoice만 만든다. */
@Component
@ConditionalOnProperty(name = "atlas.subscription.billing.enabled", havingValue = "true")
public class SubscriptionBillingScheduler {
    private static final Logger LOGGER = LoggerFactory.getLogger(SubscriptionBillingScheduler.class);
    private final SubscriptionService subscriptions;
    private final int batchSize;

    public SubscriptionBillingScheduler(SubscriptionService subscriptions,
            @Value("${atlas.subscription.billing.batch-size:50}") int batchSize) {
        this.subscriptions = subscriptions;
        this.batchSize = batchSize;
    }

    @Scheduled(initialDelayString = "${atlas.subscription.billing.initial-delay:PT1M}",
            fixedDelayString = "${atlas.subscription.billing.poll-interval:PT1M}",
            scheduler = "subscriptionBillingTaskScheduler")
    public void billDue() {
        try {
            int billed = subscriptions.generateDueInvoices(batchSize);
            if (billed > 0) {
                LOGGER.info("Generated subscription invoices for {} due subscriptions", billed);
            }
        } catch (RuntimeException failure) {
            LOGGER.warn("Subscription billing failed; failureType={}", failure.getClass().getSimpleName());
        }
    }
}

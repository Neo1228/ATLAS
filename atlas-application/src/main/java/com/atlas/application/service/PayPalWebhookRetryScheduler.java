package com.atlas.application.service;

import com.atlas.payment.dto.response.WebhookRetryResponse;
import com.atlas.payment.dto.response.PaymentWebhookResponse;
import com.atlas.payment.model.WebhookRetryFailure;
import com.atlas.payment.service.PayPalWebhookRetryService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 영속화된 검증 이벤트를 처리하며 provider API를 호출하지 않습니다. Issue #277. */
@Component
@ConditionalOnProperty(
        name = "atlas.payment.paypal.webhook-retry.worker.enabled", havingValue = "true", matchIfMissing = true)
public class PayPalWebhookRetryScheduler {
    private static final String RUNS_METRIC = "atlas.paypal.webhook.retry.runs";
    private static final String CLAIMED_METRIC = "atlas.paypal.webhook.retry.claimed";
    private static final String REAPED_METRIC = "atlas.paypal.webhook.retry.reaped";
    private static final String OUTCOMES_METRIC = "atlas.paypal.webhook.retry.outcomes";
    private static final String DURATION_METRIC = "atlas.paypal.webhook.retry.duration";
    private static final String ATTEMPT_DURATION_METRIC = "atlas.paypal.webhook.retry.attempt.duration";
    private static final String OLDEST_PENDING_AGE_METRIC = "atlas.paypal.webhook.retry.oldest_pending_age";
    private static final long FAILURE_LOG_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();
    private static final Logger log = LoggerFactory.getLogger(PayPalWebhookRetryScheduler.class);
    private final PayPalWebhookRetryService retries;
    private final PayPalWebhookService webhooks;
    private final MeterRegistry meters;
    private final AtomicReference<Double> oldestPendingAge = new AtomicReference<>();
    private final AtomicLong lastPollFailureLogNanos = new AtomicLong();
    private final long metricsIntervalNanos;
    private long lastMetricsRefreshNanos;
    private final int claimSize;
    private final double retryBudgetRatio;

    public PayPalWebhookRetryScheduler(PayPalWebhookRetryService retries, PayPalWebhookService webhooks,
            MeterRegistry meters, Duration metricsInterval) {
        this(retries, webhooks, meters, metricsInterval, 1, 0.1);
    }

    @Autowired
    public PayPalWebhookRetryScheduler(PayPalWebhookRetryService retries, PayPalWebhookService webhooks,
            MeterRegistry meters,
            @Value("${atlas.payment.paypal.webhook-retry.worker.metrics-interval:PT15S}") Duration metricsInterval,
            @Value("${atlas.payment.paypal.webhook-retry.worker.claim-size:20}") int claimSize,
            @Value("${atlas.payment.paypal.webhook-retry.worker.retry-budget-ratio:0.1}") double retryBudgetRatio) {
        if (metricsInterval == null || metricsInterval.isNegative() || metricsInterval.isZero()) {
            throw new IllegalArgumentException("PayPal webhook retry metrics interval is invalid");
        }
        this.retries = retries;
        this.webhooks = webhooks;
        this.meters = meters;
        if (claimSize < 1 || claimSize > 1_000 || retryBudgetRatio < 0 || retryBudgetRatio > 1) {
            throw new IllegalArgumentException("PayPal webhook retry claim size or budget is invalid");
        }
        this.claimSize = claimSize;
        this.retryBudgetRatio = retryBudgetRatio;
        this.metricsIntervalNanos = metricsInterval.toNanos();
        Gauge.builder(OLDEST_PENDING_AGE_METRIC, oldestPendingAge, AtomicReference::get)
                .baseUnit("seconds")
                .register(meters);
    }

    @Scheduled(initialDelayString = "${atlas.payment.paypal.webhook-retry.worker.initial-delay:PT1S}",
            fixedDelayString = "${atlas.payment.paypal.webhook-retry.worker.poll-interval:PT1S}",
            scheduler = "paypalWebhookRetryTaskScheduler")
    public void retryDueEvents() {
        Timer.Sample sample = Timer.start(meters);
        String outcome = "success";
        try {
            // 청구(만료 lease 회수 포함) 질의 지연(EDA 전환 신호 T1·T2, ADR-0103).
            Timer.Sample claimSample = Timer.start(meters);
            WebhookRetryResponse.RetryPoll poll;
            try {
                poll = claimSize == 1 ? retries.pollDue() : retries.pollDue(claimSize);
            } catch (RuntimeException failure) {
                claimSample.stop(claimTimer("failed"));
                throw failure;
            }
            List<WebhookRetryResponse.ClaimedWebhookRetry> claimed = poll.claimed();
            claimSample.stop(claimTimer(claimed.isEmpty() ? "empty" : "claimed"));
            if (poll.reapedCount() > 0) {
                Counter.builder(REAPED_METRIC).register(meters).increment(poll.reapedCount());
            }
            Counter claimedCounter = Counter.builder(CLAIMED_METRIC).register(meters);
            if (!claimed.isEmpty()) claimedCounter.increment(claimed.size());
            recordOldestPendingAge();
            int retryBudget = Math.max(1, (int) Math.ceil(claimed.size() * retryBudgetRatio));
            int retriesUsed = 0;
            for (WebhookRetryResponse.ClaimedWebhookRetry retry : claimed) {
                Timer.Sample attemptSample = Timer.start(meters);
                try {
                    PaymentWebhookResponse result;
                    try {
                        result = webhooks.processVerified(retry.event());
                    } catch (RuntimeException failure) {
                        boolean deferred = retriesUsed >= retryBudget;
                        if (!deferred) retriesUsed++;
                        recordTransientFailure(retry, failure, deferred);
                        continue;
                    }

                    try {
                        boolean recorded;
                        String resultOutcome;
                        if (result.accepted() || result.duplicate()) {
                            recorded = retries.complete(retry.event().eventId(), retry.leaseOwner());
                            resultOutcome = result.duplicate() ? "duplicate" : "accepted";
                        } else if (result.retryable()) {
                            boolean deferred = retriesUsed >= retryBudget;
                            if (deferred) {
                                recorded = retries.defer(retry.event().eventId(), retry.attempt(),
                                        retry.leaseOwner(), "Retry budget exhausted");
                                resultOutcome = "deferred";
                            } else {
                                retriesUsed++;
                                recorded = retries.reschedule(retry.event().eventId(), retry.attempt(),
                                        retry.leaseOwner(), WebhookRetryFailure.CORRELATION_MISS,
                                        "Verified event is not correlated yet");
                                resultOutcome = "rescheduled";
                            }
                        } else {
                            recorded = retries.reject(retry.event().eventId(), retry.attempt(),
                                    retry.leaseOwner(), "Verified event failed permanent validation");
                            resultOutcome = "rejected";
                        }
                        if (!recorded) {
                            logStaleClaim(retry);
                            recordOutcome("stale_claim");
                        } else {
                            recordOutcome(resultOutcome);
                        }
                    } catch (RuntimeException failure) {
                        recordOutcome("record_failure");
                        log.error("PayPal webhook 처리 결과를 기록하지 못했습니다 (event {}, attempt {}, failure type {})",
                                retry.event().eventId(), retry.attempt(), failure.getClass().getSimpleName());
                    }
                } finally {
                    attemptSample.stop(Timer.builder(ATTEMPT_DURATION_METRIC).register(meters));
                }
            }
        } catch (RuntimeException failure) {
            outcome = "failure";
            warnPollFailure(failure);
        } finally {
            Counter.builder(RUNS_METRIC).tag("outcome", outcome).register(meters).increment();
            sample.stop(Timer.builder(DURATION_METRIC).register(meters));
        }
    }

    private void recordTransientFailure(WebhookRetryResponse.ClaimedWebhookRetry retry, RuntimeException failure,
            boolean deferred) {
        log.warn("PayPal webhook 처리 실패 (event {}, attempt {}, failure type {})",
                retry.event().eventId(), retry.attempt(), failure.getClass().getSimpleName());
        try {
            boolean recorded = deferred
                    ? retries.defer(retry.event().eventId(), retry.attempt(), retry.leaseOwner(),
                            "Retry budget exhausted")
                    : retries.reschedule(retry.event().eventId(), retry.attempt(), retry.leaseOwner(),
                            WebhookRetryFailure.TRANSIENT_ERROR, "Transient webhook processing failure");
            if (!recorded) {
                logStaleClaim(retry);
                recordOutcome("stale_claim");
            } else {
                recordOutcome(deferred ? "deferred" : "transient_failure");
            }
        } catch (RuntimeException outcomeFailure) {
            recordOutcome("record_failure");
            log.error("PayPal webhook 일시 실패를 기록하지 못했습니다 (event {}, attempt {}, failure type {})",
                    retry.event().eventId(), retry.attempt(), outcomeFailure.getClass().getSimpleName());
        }
    }

    /**
     * 가장 밀린 대기 재시도가 예정 시각을 얼마나 넘겼는지 발행한다.
     * 큐가 비어도 마지막 값을 유지하며, 값을 0으로 덮지 않는다.
     * unknown을 healthy로 보고하지 않기 위해서다.
     */
    private void recordOldestPendingAge() {
        long now = System.nanoTime();
        if (lastMetricsRefreshNanos != 0 && now - lastMetricsRefreshNanos < metricsIntervalNanos) return;
        Double ageSeconds = retries.oldestPendingAgeSeconds();
        lastMetricsRefreshNanos = now;
        if (ageSeconds == null) return;
        oldestPendingAge.set(ageSeconds);
    }

    private void recordOutcome(String outcome) {
        Counter.builder(OUTCOMES_METRIC).tag("outcome", outcome).register(meters).increment();
    }

    private Timer claimTimer(String outcome) {
        return Timer.builder("atlas.queue.claim.duration").tag("queue", "paypal_webhook_retry")
                .tag("outcome", outcome).register(meters);
    }

    private void warnPollFailure(RuntimeException failure) {
        long now = System.nanoTime();
        long last = lastPollFailureLogNanos.get();
        if ((last == 0 || now - last >= FAILURE_LOG_INTERVAL_NANOS)
                && lastPollFailureLogNanos.compareAndSet(last, now)) {
            log.warn("PayPal webhook retry poll 실패 (failure type {})", failure.getClass().getSimpleName());
        }
    }
    private void logStaleClaim(WebhookRetryResponse.ClaimedWebhookRetry retry) {
        log.warn("PayPal webhook retry claim이 더 이상 유효하지 않습니다 (event {}, attempt {})",
                retry.event().eventId(), retry.attempt());
    }

}

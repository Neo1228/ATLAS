package com.atlas.application.service.payout;

import com.atlas.application.security.PayoutRecipientCipher;
import com.atlas.settlement.service.PayoutHoldCheck;
import com.atlas.payment.dto.request.PayPalPayoutRequest;
import com.atlas.payment.dto.response.PayPalPayoutBatchResponse;
import com.atlas.payment.provider.paypal.payouts.PayPalPayoutException.Classification;
import com.atlas.payment.provider.paypal.payouts.PayPalPayoutException;
import com.atlas.payment.provider.paypal.payouts.PayPalPayoutsProvider;
import com.atlas.settlement.dto.response.PayoutResponse;
import com.atlas.settlement.model.PayoutDispatchMetrics;
import com.atlas.settlement.model.PayoutDispatchRecord;
import com.atlas.settlement.model.PayoutProviderResult;
import com.atlas.settlement.model.SettlementPayoutState;
import com.atlas.settlement.service.PayoutDispatchAgePolicyService;
import com.atlas.settlement.service.PayoutDispatchOutcomeService;
import com.atlas.settlement.service.PayoutDispatchResultService;
import com.atlas.settlement.service.PayoutDispatchStore;
import com.atlas.settlement.service.PayoutFxService;
import com.atlas.settlement.service.SettlementPayoutService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "atlas.payment.paypal.payouts.worker", name = "enabled", havingValue = "true")
@ConditionalOnProperty(prefix = "atlas.payment.paypal.payouts", name = "enabled", havingValue = "true")
public class PayoutDispatchScheduler {
    private static final Logger LOGGER = LoggerFactory.getLogger(PayoutDispatchScheduler.class);
    /** 보류 재확인 간격의 하한. worker 간격(기본 5초)보다 충분히 길어 보류 행이 바쁘게 청구되지 않는다. */
    private static final Duration MIN_HOLD_RECHECK = Duration.ofMinutes(1);

    private final PayoutDispatchStore repository;
    private final PayoutDispatchOutcomeService outcomes;
    private final PayoutDispatchResultService results;
    private final SettlementPayoutService payouts;
    private final PayPalPayoutsProvider provider;
    private final PayoutRecipientCipher cipher;
    private final PayoutFxService conversions;
    private final List<PayoutHoldCheck> holds;
    private final Clock clock;
    private final MeterRegistry metrics;
    private final AtomicReference<PayoutDispatchMetrics> metricSnapshot;
    private final int batchSize;
    private final Duration leaseDuration, holdRecheckMaxInterval;
    private final PayoutDispatchAgePolicyService ageLimits;
    private final int maxAttempts;

    public PayoutDispatchScheduler(PayoutDispatchStore repository, PayoutDispatchOutcomeService outcomes,
            PayoutDispatchResultService results, SettlementPayoutService payouts, PayPalPayoutsProvider provider,
            PayoutRecipientCipher cipher, PayoutFxService conversions, List<PayoutHoldCheck> holds,
            PayoutDispatchAgePolicyService ageLimits,
            Clock clock, MeterRegistry metrics,
            @Value("${atlas.payment.paypal.payouts.worker.batch-size:1}") int batchSize,
            @Value("${atlas.payment.paypal.payouts.worker.lease-duration:PT60S}") Duration leaseDuration,
            @Value("${atlas.payment.paypal.payouts.worker.max-attempts:8}") int maxAttempts,
            @Value("${atlas.payment.paypal.payouts.worker.hold-recheck-max-interval:PT1H}") Duration holdRecheckMaxInterval) {
        this.repository = Objects.requireNonNull(repository);
        this.outcomes = Objects.requireNonNull(outcomes);
        this.results = Objects.requireNonNull(results);
        this.payouts = Objects.requireNonNull(payouts);
        this.provider = Objects.requireNonNull(provider);
        this.cipher = Objects.requireNonNull(cipher);
        this.conversions = Objects.requireNonNull(conversions);
        this.holds = List.copyOf(holds);
        this.ageLimits = Objects.requireNonNull(ageLimits);
        this.clock = Objects.requireNonNull(clock);
        this.metrics = Objects.requireNonNull(metrics);
        if (batchSize <= 0 || maxAttempts <= 0 || leaseDuration.isNegative() || leaseDuration.isZero()
                || holdRecheckMaxInterval.isNegative() || holdRecheckMaxInterval.isZero()) {
            throw new IllegalArgumentException("Payout worker limits and durations must be positive");
        }
        this.batchSize = batchSize;
        this.leaseDuration = leaseDuration;
        this.maxAttempts = maxAttempts;
        this.holdRecheckMaxInterval = holdRecheckMaxInterval;
        metricSnapshot = new AtomicReference<>(new PayoutDispatchMetrics(0, 0, 0, 0, 0, 0));
        metrics.gauge("payout.dispatch.backlog", metricSnapshot, value -> value.get().backlog());
        metrics.gauge("payout.dispatch.leased", metricSnapshot, value -> value.get().leased());
        metrics.gauge("payout.dispatch.needs_review", metricSnapshot, value -> value.get().needsReview());
        metrics.gauge("payout.dispatch.completed", metricSnapshot, value -> value.get().completed());
        metrics.gauge("payout.dispatch.failed", metricSnapshot, value -> value.get().failed());
        metrics.gauge("payout.dispatch.oldest_age_seconds", metricSnapshot,
                value -> value.get().oldestAgeSeconds());
    }

    @Scheduled(fixedDelayString = "${atlas.payment.paypal.payouts.worker.poll-interval:PT5S}",
               initialDelayString = "${atlas.payment.paypal.payouts.worker.initial-delay:PT5S}",
               scheduler = "payoutDispatchTaskScheduler")
    public void dispatchDue() {
        // 청구 질의 지연(EDA 전환 신호 T1·T2, ADR-0103).
        Timer.Sample claimSample = Timer.start(metrics);
        List<PayoutDispatchRecord> claimed;
        try {
            claimed = repository.claim(batchSize, leaseDuration);
        } catch (RuntimeException failure) {
            claimSample.stop(claimTimer("failed"));
            throw failure;
        }
        claimSample.stop(claimTimer(claimed.isEmpty() ? "empty" : "claimed"));
        try {
            for (PayoutDispatchRecord record : claimed) process(record);
        } finally {
            metricSnapshot.set(repository.metricsSnapshot());
        }
    }

    private Timer claimTimer(String outcome) {
        return Timer.builder("atlas.queue.claim.duration").tag("queue", "settlement_payout_dispatch_outbox")
                .tag("outcome", outcome).register(metrics);
    }

    private void process(PayoutDispatchRecord r) {
        // PayPal 생성 요청 직전 시각(provider_handoff_at)이 없으면 PayPal은 이 sender_batch_id를 본 적이 없다.
        // 그때만 PayPal 중복 방지 창(30일)에 묶인 max-unknown-age 대신 max-hold-age를 쓴다(ADR-0118 결정 3, 7).
        // 지급 상태로는 판단하지 않는다. 나이 검토 직전의 취소 fence와 운영자 requeue가 송금 없이 상태를 옮긴다.
        boolean beforeHandoff = r.providerHandoffAt() == null;
        try {
            PayPalPayoutBatchResponse batch;
            if (r.providerBatchId() == null) {
                PayoutResponse.SellerPayout payout = payouts.find(r.payoutId());
                if (expireIfDue(r, beforeHandoff)) return;
                // 보류 사유(PayoutHoldCheck: 계정 정지·폐쇄, 분쟁)가 있으면 PayPal을 부르지 않고 시도 횟수도 쓰지 않은 채
                // holdDelay 뒤에 다시 본다. 지급 상태는 바꾸지 않아 사유가 풀리면 그다음 확인에서 나간다.
                // 취소된 지급은 보류하지 않고 아래 fence에서 outbox를 닫는다(ADR-0112, ADR-0118).
                Optional<String> hold = holdReason(payout.sellerId());
                if (hold.isPresent() && payout.state() != SettlementPayoutState.CANCELLED) {
                    if (outcomes.held(r, holdDelay(r), hold.get())) outcome("held");
                    return;
                }
                // 이미 취소된 payout이 PayPal에 도달하지 못하게 하는 linearization fence다.
                if (!payouts.beginDispatch(r.payoutId())) { outcomes.cancel(r); outcome("cancelled"); return; }
                // 생성 요청 전에 handoff 시각을 커밋한다. 이 문장이 실패하면 아래 요청은 나가지 않는다.
                beforeHandoff = false;
                repository.recordProviderHandoff(r.payoutId());
                String recipient = cipher.decrypt(r.recipientEmailCiphertext());
                PayPalPayoutRequest request = new PayPalPayoutRequest(r.senderBatchId(), r.senderItemId(),
                        r.paypalRequestId(), recipient, r.providerAmountMinor(), "USD");
                Timer.Sample sample = Timer.start(metrics);
                try {
                    batch = provider.createBatch(request);
                } finally {
                    sample.stop(metrics.timer("payout.dispatch.provider.duration", "operation", "create"));
                }
            } else {
                if (expireIfDue(r, false)) return;
                Timer.Sample sample = Timer.start(metrics);
                try {
                    batch = provider.getBatch(r.providerBatchId());
                } finally {
                    sample.stop(metrics.timer("payout.dispatch.provider.duration", "operation", "reconcile"));
                }
            }
            handleBatch(r, batch);
        } catch (PayPalPayoutException ex) {
            handleProviderException(r, ex);
        } catch (RuntimeException ex) {
            // exception message와 provider 응답 본문은 저장하거나 로그로 남기지 않는다.
            retryOrReview(r, "DISPATCH_ERROR", beforeHandoff);
        }
    }

    private void handleBatch(PayoutDispatchRecord r, PayPalPayoutBatchResponse batch) {
        if (batch == null) {
            review(r, "INVALID_BATCH_ID");
            return;
        }
        PayoutDispatchResultService.Result result = results.handle(r, providerResult(batch), backoff(r));
        if (result.metric() != null) outcome(result.metric());
    }

    private static PayoutProviderResult providerResult(PayPalPayoutBatchResponse batch) {
        List<PayoutProviderResult.Item> items = batch.items().stream().map(PayoutDispatchScheduler::providerItem).toList();
        return new PayoutProviderResult(batch.batchId(), batch.senderBatchId(), batch.rawBatchStatus(),
                PayoutProviderResult.BatchStatus.valueOf(batch.batchStatus().name()), items);
    }

    private static PayoutProviderResult.Item providerItem(PayPalPayoutBatchResponse.Item item) {
        boolean conversionPresent = item.currencyConversionPresent() || item.conversionFromAmount() != null
                || item.conversionFromCurrency() != null || item.conversionToAmount() != null
                || item.conversionToCurrency() != null || item.conversionRate() != null;
        PayoutProviderResult.Conversion conversion = new PayoutProviderResult.Conversion(conversionPresent,
                item.conversionFromCurrency(), item.conversionFromAmount(), item.conversionToCurrency(),
                item.conversionToAmount(), item.conversionRate());
        return new PayoutProviderResult.Item(item.itemId(), item.senderItemId(), item.rawTransactionStatus(),
                PayoutProviderResult.Status.valueOf(item.transactionStatus().name()), item.currency(), item.amount(),
                item.fee(), item.feeCurrency(), conversion);
    }

    private void handleProviderException(PayoutDispatchRecord r, PayPalPayoutException exception) {
        Classification classification = exception.getClassification();
        // 사유를 DB에는 분류 코드로만 남기므로, 거절 상태 코드와 PayPal 오류 이름은 로그로 남긴다(수취인 값은 싣지 않는다).
        LOGGER.warn("payout provider exception payoutId={} classification={} detail={}",
                r.payoutId(), classification, exception.getMessage());
        if (classification == Classification.DEFINITIVE_NO_SEND) {
            if (outcomes.fail(r, null, null, null, null, "PROVIDER_REJECTED", null, null)) outcome("failed");
        } else if (classification == Classification.DUPLICATE_BATCH) {
            String originalBatchId = exception.getOriginalBatchId();
            if (!safeProviderId(originalBatchId)) {
                review(r, "DUPLICATE_WITHOUT_BATCH_ID");
            } else if (outcomes.accepted(r, originalBatchId, "UNKNOWN", null, null,
                    null, null, backoff(r))) {
                outcome("duplicate_waiting");
            }
        } else if (classification == Classification.RETRYABLE) {
            retryOrReview(r, "PROVIDER_RETRYABLE");
        } else {
            retryOrReview(r, "PROVIDER_UNKNOWN");
        }
    }

    private Optional<String> holdReason(UUID sellerId) {
        for (PayoutHoldCheck check : holds) {
            Optional<String> reason = check.holdReason(sellerId);
            if (reason.isPresent()) return reason;
        }
        return Optional.empty();
    }

    private void retryOrReview(PayoutDispatchRecord r, String code) {
        retryOrReview(r, code, false);
    }

    private void retryOrReview(PayoutDispatchRecord r, String code, boolean beforeHandoff) {
        if (expired(r, beforeHandoff)) {
            review(r, "MAX_ATTEMPTS_OR_AGE");
        } else if (outcomes.retry(r, backoff(r), code)) {
            outcome("retry");
        }
    }

    private void review(PayoutDispatchRecord r, String code) {
        if (outcomes.review(r, code)) outcome("needs_review");
    }

    /** 한도를 넘긴 행을 닫는다. 이미 취소된 지급이면 outbox를 취소하고, 아니면 NEEDS_REVIEW로 넘긴다. */
    private boolean expireIfDue(PayoutDispatchRecord r, boolean beforeHandoff) {
        if (!expired(r, beforeHandoff)) return false;
        if (r.providerBatchId() == null && !payouts.beginDispatch(r.payoutId())) {
            outcomes.cancel(r);
            outcome("cancelled");
        } else {
            boolean holdAge = beforeHandoff && ageLimits.exceeded(r, true, clock.instant());
            review(r, holdAge ? "MAX_HOLD_AGE" : "MAX_ATTEMPTS_OR_AGE");
        }
        return true;
    }

    private boolean expired(PayoutDispatchRecord r, boolean beforeHandoff) {
        return ageLimits.exceeded(r, beforeHandoff, clock.instant())
                || (r.providerBatchId() == null && r.attemptCount() >= maxAttempts);
    }

    private Duration age(PayoutDispatchRecord r) {
        return Duration.between(r.firstEnqueuedAt(), clock.instant());
    }

    private static Duration backoff(PayoutDispatchRecord record) {
        long seconds = Math.min(3600L, 1L << Math.min(12, Math.max(0, record.attemptCount() - 1)));
        return Duration.ofMillis(seconds * 1_000L * jitterPercent(record) / 100L);
    }

    /**
     * 보류 재확인 간격: 승인 뒤 지난 시간의 10%, 최소 1분, 최대 hold-recheck-max-interval(기본 1시간). 짧은 보류는 금방
     * 풀리고, 오래된 보류는 시간당 한 번만 청구 자리를 쓴다. 시도 횟수와 무관하다(ADR-0118).
     */
    private Duration holdDelay(PayoutDispatchRecord record) {
        long millis = Math.min(holdRecheckMaxInterval.toMillis(),
                Math.max(MIN_HOLD_RECHECK.toMillis(), age(record).toMillis() / 10));
        return Duration.ofMillis(millis * jitterPercent(record) / 100L);
    }

    /** 같은 순간에 승인된 지급들이 한꺼번에 깨지 않도록 지급마다 80~120%로 흩는다. */
    private static long jitterPercent(PayoutDispatchRecord record) {
        return 80L + Math.floorMod(record.payoutId().hashCode(), 41);
    }

    private static boolean safeProviderId(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,128}");
    }
    private void outcome(String result) { metrics.counter("payout.dispatch.outcomes", "result", result).increment(); }
}

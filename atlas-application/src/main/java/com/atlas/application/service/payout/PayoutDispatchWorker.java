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
import com.atlas.settlement.model.SettlementPayoutState;
import com.atlas.settlement.service.PayoutDispatchStore;
import com.atlas.settlement.service.SettlementPayoutService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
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
public class PayoutDispatchWorker {
    private static final Logger LOGGER = LoggerFactory.getLogger(PayoutDispatchWorker.class);
    /** 보류 재확인 간격의 하한. worker 간격(기본 5초)보다 충분히 길어 보류 행이 바쁘게 청구되지 않는다. */
    private static final Duration MIN_HOLD_RECHECK = Duration.ofMinutes(1);

    private final PayoutDispatchStore repository;
    private final PayoutDispatchOutcomeService outcomes;
    private final SettlementPayoutService payouts;
    private final PayPalPayoutsProvider provider;
    private final PayoutRecipientCipher cipher;
    private final PayoutFxConversionService conversions;
    private final List<PayoutHoldCheck> holds;
    private final Clock clock;
    private final MeterRegistry metrics;
    private final AtomicReference<PayoutDispatchMetrics> metricSnapshot;
    private final int batchSize;
    private final Duration leaseDuration, maxUnknownAge, maxWaitingAge, holdRecheckMaxInterval, maxHoldAge;
    private final int maxAttempts;

    public PayoutDispatchWorker(PayoutDispatchStore repository, PayoutDispatchOutcomeService outcomes,
            SettlementPayoutService payouts, PayPalPayoutsProvider provider, PayoutRecipientCipher cipher,
            PayoutFxConversionService conversions, List<PayoutHoldCheck> holds, Clock clock, MeterRegistry metrics,
            @Value("${atlas.payment.paypal.payouts.worker.batch-size:1}") int batchSize,
            @Value("${atlas.payment.paypal.payouts.worker.lease-duration:PT60S}") Duration leaseDuration,
            @Value("${atlas.payment.paypal.payouts.worker.max-attempts:8}") int maxAttempts,
            @Value("${atlas.payment.paypal.payouts.worker.max-unknown-age:P29D}") Duration maxUnknownAge,
            @Value("${atlas.payment.paypal.payouts.worker.max-waiting-age:P60D}") Duration maxWaitingAge,
            @Value("${atlas.payment.paypal.payouts.worker.hold-recheck-max-interval:PT1H}") Duration holdRecheckMaxInterval,
            @Value("${atlas.payment.paypal.payouts.worker.max-hold-age:P60D}") Duration maxHoldAge) {
        this.repository = Objects.requireNonNull(repository);
        this.outcomes = Objects.requireNonNull(outcomes);
        this.payouts = Objects.requireNonNull(payouts);
        this.provider = Objects.requireNonNull(provider);
        this.cipher = Objects.requireNonNull(cipher);
        this.conversions = Objects.requireNonNull(conversions);
        this.holds = List.copyOf(holds);
        this.clock = Objects.requireNonNull(clock);
        this.metrics = Objects.requireNonNull(metrics);
        if (batchSize <= 0 || maxAttempts <= 0 || leaseDuration.isNegative() || leaseDuration.isZero()
                || maxUnknownAge.isNegative() || maxUnknownAge.isZero()
                || maxWaitingAge.isNegative() || maxWaitingAge.isZero()
                || holdRecheckMaxInterval.isNegative() || holdRecheckMaxInterval.isZero()
                || maxHoldAge.isNegative() || maxHoldAge.isZero()) {
            throw new IllegalArgumentException("Payout worker limits and durations must be positive");
        }
        this.batchSize = batchSize;
        this.leaseDuration = leaseDuration;
        this.maxAttempts = maxAttempts;
        this.maxUnknownAge = maxUnknownAge;
        this.maxWaitingAge = maxWaitingAge;
        this.holdRecheckMaxInterval = holdRecheckMaxInterval;
        this.maxHoldAge = maxHoldAge;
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
               initialDelayString = "${atlas.payment.paypal.payouts.worker.initial-delay:PT5S}")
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
        // 지급이 아직 APPROVED이면 beginDispatch가 한 번도 성공하지 않았고 PayPal은 이 sender_batch_id를 본 적이 없다.
        // 그때만 PayPal 중복 방지 창(30일)에 묶인 max-unknown-age 대신 max-hold-age를 쓴다(ADR-0118).
        boolean beforeHandoff = false;
        try {
            PayPalPayoutBatchResponse batch;
            if (r.providerBatchId() == null) {
                PayoutResponse.SellerPayout payout = payouts.find(r.payoutId());
                beforeHandoff = payout.state() == SettlementPayoutState.APPROVED;
                if (expireIfDue(r, beforeHandoff)) return;
                // 보류 사유(PayoutHoldCheck: 계정 정지·폐쇄, 분쟁)가 있으면 PayPal을 부르지 않고 시도 횟수도 쓰지 않은 채
                // holdDelay 뒤에 다시 본다. 지급 상태는 바꾸지 않아 사유가 풀리면 그다음 확인에서 나간다.
                // 취소된 지급은 보류하지 않고 아래 fence에서 outbox를 닫는다(ADR-0112, ADR-0118).
                Optional<String> hold = holdReason(payout.sellerId());
                if (hold.isPresent() && payout.state() != SettlementPayoutState.CANCELLED) {
                    if (outcomes.held(r, holdDelay(r), hold.get())) outcome("held");
                    return;
                }
                beforeHandoff = false;
                // Linearization fence prevents a payout already cancelled from reaching PayPal.
                if (!payouts.beginDispatch(r.payoutId())) { outcomes.cancel(r); outcome("cancelled"); return; }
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
            // Do not persist/log exception messages or provider response bodies.
            retryOrReview(r, "DISPATCH_ERROR", beforeHandoff);
        }
    }

    private void handleBatch(PayoutDispatchRecord r, PayPalPayoutBatchResponse batch) {
        if (batch == null || !safeProviderId(batch.batchId())) {
            review(r, "INVALID_BATCH_ID");
            return;
        }
        boolean batchMismatch = r.providerBatchId() != null && !r.providerBatchId().equals(batch.batchId());
        boolean senderMismatch = batch.senderBatchId() != null
                && !r.senderBatchId().equals(batch.senderBatchId());
        boolean missingSenderOnCreate = r.providerBatchId() == null && batch.senderBatchId() == null;
        if (batchMismatch || senderMismatch || missingSenderOnCreate) {
            review(r, "BATCH_ID_MISMATCH");
            return;
        }
        String batchStatus = safe(batch.rawBatchStatus(), "UNKNOWN");
        List<PayPalPayoutBatchResponse.Item> items = batch.items().stream()
                .filter(item -> r.senderItemId().equals(item.senderItemId())).toList();
        if (items.size() > 1) {
            outcomes.reviewWithEvidence(r, batch.batchId(), batchStatus, null, null, "ITEM_MISMATCH");
            outcome("needs_review");
            return;
        }
        if (items.isEmpty()) {
            if (isTerminalBatchFailure(batch.batchStatus())) {
                outcomes.reviewWithEvidence(r, batch.batchId(), batchStatus, null, null, "BATCH_FAILED_WITHOUT_ITEM");
                outcome("needs_review");
            } else if (outcomes.accepted(r, batch.batchId(), batchStatus, null, null,
                    null, null, backoff(r))) {
                outcome("waiting");
            }
            return;
        }
        PayPalPayoutBatchResponse.Item item = items.getFirst();
        String itemStatus = safe(item.rawTransactionStatus(), "UNKNOWN");
        PayPalPayoutBatchResponse.TransactionStatus status = item.transactionStatus();
        String providerItemId = safeProviderId(item.itemId()) ? item.itemId() : null;
        if (hasUnsupportedRecipientConversion(item, r.providerAmountMinor())) {
            outcomes.reviewWithEvidence(r, batch.batchId(), batchStatus, providerItemId,
                    itemStatus, "RECIPIENT_CURRENCY_CONVERSION");
            outcome("needs_review");
            return;
        }
        if (!"USD".equalsIgnoreCase(item.currency()) || item.amount() == null
                || item.amount().compareTo(BigDecimal.valueOf(r.providerAmountMinor(), 2)) != 0) {
            outcomes.reviewWithEvidence(r, batch.batchId(), batchStatus, providerItemId,
                    itemStatus, "AMOUNT_OR_CURRENCY_MISMATCH");
            outcome("needs_review");
            return;
        }
        if (status == PayPalPayoutBatchResponse.TransactionStatus.SUCCESS) {
            if (providerItemId == null || item.fee() == null || item.fee().signum() < 0
                    || !"USD".equalsIgnoreCase(item.feeCurrency())) {
                outcomes.reviewWithEvidence(r, batch.batchId(), batchStatus, providerItemId,
                        itemStatus, "FEE_OR_ITEM_ID_MISSING");
                outcome("needs_review");
                return;
            }
            try {
                long feeMinor = item.fee().movePointRight(2).setScale(0, RoundingMode.UNNECESSARY).longValueExact();
                long feeWon = conversions.usdAmountToWonCeiling(item.fee(), r.fxRateWonPerUsd());
                if (outcomes.complete(r, batch.batchId(), batchStatus, item.itemId(), itemStatus, feeMinor, feeWon)) {
                    outcome("completed");
                }
            } catch (ArithmeticException | IllegalArgumentException exception) {
                outcomes.reviewWithEvidence(r, batch.batchId(), batchStatus, providerItemId,
                        itemStatus, "INVALID_PROVIDER_FEE");
                outcome("needs_review");
            }
        } else if (status == PayPalPayoutBatchResponse.TransactionStatus.UNCLAIMED) {
            if (outcomes.unclaimed(r, batch.batchId(), batchStatus, providerItemId, itemStatus,
                    null, null, backoff(r))) outcome("unclaimed");
        } else if (isWaitingItemStatus(status)) {
            if (outcomes.accepted(r, batch.batchId(), batchStatus, providerItemId, itemStatus,
                    null, null, backoff(r))) outcome("waiting");
        } else if (isDefinitiveFailure(status)) {
            if (providerItemId == null || item.fee() == null || item.fee().signum() != 0
                    || !"USD".equalsIgnoreCase(item.feeCurrency())) {
                outcomes.reviewWithEvidence(r, batch.batchId(), batchStatus, providerItemId,
                        itemStatus, "FAILED_FEE_UNCONFIRMED");
                outcome("needs_review");
            } else if (outcomes.fail(r, batch.batchId(), batchStatus, providerItemId,
                    itemStatus, "PROVIDER_ITEM_FAILED", 0L, 0L)) {
                outcome("failed");
            }
        } else {
            outcomes.reviewWithEvidence(r, batch.batchId(), batchStatus, providerItemId,
                    itemStatus, "UNKNOWN_PROVIDER_STATUS");
            outcome("needs_review");
        }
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
            review(r, beforeHandoff && age(r).compareTo(maxHoldAge) >= 0 ? "MAX_HOLD_AGE" : "MAX_ATTEMPTS_OR_AGE");
        }
        return true;
    }

    private boolean expired(PayoutDispatchRecord r, boolean beforeHandoff) {
        Duration maxAge = r.providerBatchId() != null ? maxWaitingAge : beforeHandoff ? maxHoldAge : maxUnknownAge;
        return age(r).compareTo(maxAge) >= 0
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

    private static boolean isWaitingItemStatus(PayPalPayoutBatchResponse.TransactionStatus status) {
        return status == PayPalPayoutBatchResponse.TransactionStatus.PENDING
                || status == PayPalPayoutBatchResponse.TransactionStatus.PROCESSING;
    }

    private static boolean isDefinitiveFailure(PayPalPayoutBatchResponse.TransactionStatus status) {
        return status == PayPalPayoutBatchResponse.TransactionStatus.FAILED
                || status == PayPalPayoutBatchResponse.TransactionStatus.DENIED;
    }

    private static boolean hasUnsupportedRecipientConversion(PayPalPayoutBatchResponse.Item item, long payoutAmountMinor) {
        boolean hasConversionFacts = item.currencyConversionPresent() || item.conversionFromAmount() != null
                || item.conversionFromCurrency() != null || item.conversionToAmount() != null
                || item.conversionToCurrency() != null || item.conversionRate() != null;
        if (!hasConversionFacts) return false;
        BigDecimal expected = BigDecimal.valueOf(payoutAmountMinor, 2);
        return !"USD".equalsIgnoreCase(item.conversionFromCurrency())
                || !"USD".equalsIgnoreCase(item.conversionToCurrency())
                || item.conversionFromAmount() == null || item.conversionFromAmount().compareTo(expected) != 0
                || item.conversionToAmount() == null || item.conversionToAmount().compareTo(expected) != 0
                || item.conversionRate() == null || item.conversionRate().compareTo(BigDecimal.ONE) != 0;
    }
    private static boolean isTerminalBatchFailure(PayPalPayoutBatchResponse.BatchStatus status) {
        return switch (status) {
            case FAILED, DENIED, CANCELED, CANCELLED -> true;
            case PENDING, PROCESSING, SUCCESS, UNKNOWN -> false;
        };
    }

    private static boolean safeProviderId(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,128}");
    }
    private static String safe(String s) { return safe(s, null); }
    private static String safe(String s, String fallback) {
        if (s == null) return fallback;
        String value = s.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9_]", "_");
        return value.length() > 32 ? value.substring(0, 32) : value;
    }
    private void outcome(String result) { metrics.counter("payout.dispatch.outcomes", "result", result).increment(); }
}

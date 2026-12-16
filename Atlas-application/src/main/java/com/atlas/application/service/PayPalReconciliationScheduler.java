package com.atlas.application.service;

import com.atlas.payment.service.PayPalReconciliationCheckpointService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.payment.provider.PayPalReconciliationProvider;
import com.atlas.payment.provider.PayPalReconciliationProvider.PayPalDisputePage;
import com.atlas.payment.provider.paypal.PayPalDisputeSnapshot;
import com.atlas.payment.provider.paypal.PayPalRefundSnapshot;
import com.atlas.payment.service.PayPalPullReconciliationService;
import com.atlas.payment.service.PayPalPullReconciliationService.PullResult;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.math.BigDecimal;
import java.util.HexFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PayPal pull 대조는 provider/payment/ledger 불일치에 대해 읽기 전용이고 인스턴스 간 lease로 펜스된다.
 *
 * <p>{@code atlas.payment.paypal.reconciliation.worker.enabled=false}로 끈다(기본 켜짐). 컨텍스트가 뜬 60초와 90초 뒤에
 * PayPal을 한 번씩 부르므로, provider 호출 수를 세는 시험(saga crash 열거)은 이 worker를 꺼야 호출이 섞이지 않는다.
 */
@Component
@ConditionalOnProperty(name = "atlas.payment.provider", havingValue = "paypal")
@ConditionalOnProperty(name = "atlas.payment.paypal.reconciliation.worker.enabled", havingValue = "true",
        matchIfMissing = true)
public class PayPalReconciliationScheduler {
    private static final Logger log = LoggerFactory.getLogger(PayPalReconciliationScheduler.class);
    private static final String TRANSACTIONS_JOB = "paypal-transactions-daily";
    private static final String DISPUTES_JOB = "paypal-disputes-refunds";
    private static final Duration DISPUTE_OVERLAP = Duration.ofMinutes(5);
    private static final int REFUND_PAGE_SIZE = 500;
    /** 한 번의 실행에서 따라잡는 최대 일수. 오래 멈춘 뒤 폭주하지 않게 제한한다. */
    private static final int MAX_TRANSACTION_WINDOWS = 31;

    private final PayPalReconciliationCheckpointService checkpoints;
    private final PayPalTransactionReconciliationService transactions;
    private final PayPalReconciliationProvider paypal;
    private final PayPalPullReconciliationService pullPayments;
    private final OrderRefundService orderRefunds;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    @Autowired
    public PayPalReconciliationScheduler(PayPalReconciliationCheckpointService checkpoints,
            PayPalTransactionReconciliationService transactions, PayPalReconciliationProvider paypal,
            PayPalPullReconciliationService pullPayments, OrderRefundService orderRefunds,
            PlatformTransactionManager transactionManager, Clock clock) {
        this.checkpoints = Objects.requireNonNull(checkpoints);
        this.transactions = Objects.requireNonNull(transactions);
        this.paypal = Objects.requireNonNull(paypal);
        this.pullPayments = Objects.requireNonNull(pullPayments);
        this.orderRefunds = Objects.requireNonNull(orderRefunds);
        this.transactionTemplate = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.clock = Objects.requireNonNull(clock);
    }

    @Scheduled(initialDelay = 60_000, fixedDelay = 86_400_000, scheduler = "paypalReconciliationTaskScheduler")
    public void reconcileDailyTransactions() {
        UUID token = UUID.randomUUID();
        if (!checkpoints.claim(TRANSACTIONS_JOB, token)) return;
        try {
            Instant now = clock.instant();
            Instant start = checkpoints.lastSuccessfulAt(TRANSACTIONS_JOB)
                    .orElseGet(() -> now.atZone(ZoneOffset.UTC).toLocalDate().minusDays(1)
                            .atStartOfDay(ZoneOffset.UTC).toInstant());
            Instant end = start.plus(1, ChronoUnit.DAYS);
            if (end.isAfter(now)) {
                checkpoints.release(TRANSACTIONS_JOB, token);
                return;
            }
            int windows = 0;
            while (!end.isAfter(now) && windows < MAX_TRANSACTION_WINDOWS) {
                var result = transactions.reconcile(start, end, () -> renew(TRANSACTIONS_JOB, token));
                log.info("PayPal transaction reconciliation window 완료: windowStart={}, windowEnd={}, pages={}, providerRows={}, matched={}, unmatched={}, mismatched={}",
                        start, end, result.pages(), result.providerRows(), result.matchedRows(), result.unmatchedRows(),
                        result.mismatchedRows());
                result.rows().stream()
                        .filter(row -> row.disposition() != PayPalTransactionReconciliationService.Disposition.MATCHED)
                        .limit(100)
                        .forEach(row -> log.warn("PayPal transaction 불일치: transactionId={}, disposition={}, reason={}",
                                row.transactionId(), row.disposition(), row.reason()));
                if (result.unmatchedRows() + result.mismatchedRows() > 100) {
                    log.warn("PayPal transaction 불일치 상세 생략: total={}, emitted=100",
                            result.unmatchedRows() + result.mismatchedRows());
                }
                // 윈도우마다 cursor를 전진시켜 오래 멈춘 뒤에도 backlog가 줄어들게 한다.
                if (!checkpoints.advance(TRANSACTIONS_JOB, token, end)) {
                    throw new IllegalStateException("PayPal transaction reconciliation lease was lost");
                }
                start = end;
                end = start.plus(1, ChronoUnit.DAYS);
                windows++;
            }
            if (!checkpoints.complete(TRANSACTIONS_JOB, token, start)) {
                throw new IllegalStateException("PayPal transaction reconciliation lease was lost");
            }
        } catch (RuntimeException failure) {
            checkpoints.release(TRANSACTIONS_JOB, token);
            log.warn("PayPal transaction reconciliation 미완료, cursor는 그대로 유지됩니다",
                    failure);
        }
    }

    @Scheduled(initialDelay = 90_000, fixedDelay = 86_400_000, scheduler = "paypalReconciliationTaskScheduler")
    public void reconcileMissedDisputesAndRefunds() {
        UUID token = UUID.randomUUID();
        if (!checkpoints.claim(DISPUTES_JOB, token)) return;
        try {
            Instant end = clock.instant();
            Instant earliestSupported = end.minus(Duration.ofDays(179));
            Instant start = checkpoints.lastSuccessfulAt(DISPUTES_JOB)
                    .map(previous -> previous.minus(DISPUTE_OVERLAP))
                    .orElse(earliestSupported);
            if (start.isBefore(earliestSupported)) {
                throw new IllegalStateException("PayPal disputes history gap exceeds the documented 180-day API window");
            }
            reconcileDisputes(start, end, token);
            reconcileRefunds(token);
            if (!checkpoints.complete(DISPUTES_JOB, token, end)) {
                throw new IllegalStateException("PayPal dispute/refund reconciliation lease was lost");
            }
        } catch (RuntimeException failure) {
            checkpoints.release(DISPUTES_JOB, token);
            log.warn("PayPal dispute/refund reconciliation 미완료, cursor는 그대로 유지됩니다", failure);
        }
    }

    private void reconcileDisputes(Instant start, Instant end, UUID token) {
        int pageNumber = 1;
        while (true) {
            PayPalDisputePage page = paypal.listDisputes(start, end, pageNumber);
            if (page.page() != pageNumber) throw new IllegalStateException("PayPal disputes page mismatch");
            for (String disputeId : page.disputeIds()) {
                PayPalDisputeSnapshot snapshot = paypal.getDispute(disputeId);
                if (!disputeId.equals(snapshot.disputeId())) {
                    throw new IllegalStateException("PayPal dispute response ID did not match requested ID");
                }
                applyDispute(snapshot);
                renew(DISPUTES_JOB, token);
            }
            if (!page.hasMore()) break;
            if (pageNumber == 50) {
                throw new IllegalStateException("PayPal disputes result exceeds the documented 50-page limit");
            }
            pageNumber++;
            renew(DISPUTES_JOB, token);
        }
        log.info("PayPal disputes reconciliation 완료: pages={}", pageNumber);
    }

    private void reconcileRefunds(UUID token) {
        UUID afterOperationId = null;
        int inspected = 0;
        while (true) {
            List<PayPalPullReconciliationService.RefundCandidate> candidates =
                    pullPayments.pendingRefunds(afterOperationId, REFUND_PAGE_SIZE);
            if (candidates.isEmpty()) break;
            for (PayPalPullReconciliationService.RefundCandidate candidate : candidates) {
                afterOperationId = candidate.operationId();
                if (candidate.providerRefundId() == null || candidate.providerRefundId().isBlank()) continue;
                PayPalRefundSnapshot snapshot = paypal.getRefundSnapshot(candidate.providerRefundId());
                // 항목마다 lease를 갱신한다. 한 페이지(최대 500건)를 다 돈 뒤에만 갱신하면 60초 lease가 먼저 끝난다.
                renew(DISPUTES_JOB, token);
                if (!candidate.providerRefundId().equals(snapshot.refundId())) continue;
                applyRefund(candidate.operationId(), snapshot);
                inspected++;
            }
            renew(DISPUTES_JOB, token);
            if (candidates.size() < REFUND_PAGE_SIZE) break;
        }
        log.info("PayPal pending/unknown refund reconciliation 완료: queried={}", inspected);
    }

    private void applyDispute(PayPalDisputeSnapshot snapshot) {
        String factsHash = factsHash(snapshot.disputeId(), snapshot.status(), snapshot.state(),
                snapshot.updateTime() == null ? null : snapshot.updateTime().toString(), snapshot.sellerTransactionId(),
                text(snapshot.sellerTransactionAmount()), snapshot.sellerTransactionCurrency(),
                text(snapshot.disputeAmount()), snapshot.disputeCurrency(), snapshot.outcomeCode(),
                text(snapshot.amountRefunded()), snapshot.refundedCurrency());
        transactionTemplate.executeWithoutResult(status -> {
            PullResult result = pullPayments.applyDispute(snapshot, factsHash);
            if (!result.duplicate() && result.providerAdjustmentId() != null) {
                orderRefunds.applyProviderAdjustment(result.providerAdjustmentId());
            }
        });
    }

    private void applyRefund(UUID operationId, PayPalRefundSnapshot snapshot) {
        String factsHash = factsHash(snapshot.refundId(), snapshot.status(), text(snapshot.amount()), snapshot.currency());
        transactionTemplate.executeWithoutResult(status -> {
            PullResult result = pullPayments.applyRefund(operationId, snapshot, factsHash);
            if (!result.duplicate() && result.refundOperationId() != null) {
                orderRefunds.reconcilePayPalRefund(result.refundOperationId());
            }
        });
    }

    private void renew(String job, UUID token) {
        if (!checkpoints.renew(job, token)) throw new IllegalStateException("PayPal reconciliation lease was lost");
    }

    private static String factsHash(String... facts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String fact : facts) {
                if (fact == null) {
                    digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(-1).array());
                } else {
                    byte[] bytes = fact.getBytes(StandardCharsets.UTF_8);
                    digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
                    digest.update(bytes);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }

    private static String text(BigDecimal value) {
        return value == null ? null : value.toPlainString();
    }
}

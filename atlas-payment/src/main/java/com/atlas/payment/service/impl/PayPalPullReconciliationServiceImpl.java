package com.atlas.payment.service.impl;

import com.atlas.payment.model.PaymentRefundState;
import com.atlas.payment.provider.paypal.PayPalDisputeSnapshot;
import com.atlas.payment.provider.paypal.PayPalRefundSnapshot;
import com.atlas.payment.provider.paypal.PayPalRefundStatus;
import com.atlas.payment.repository.PaymentAttemptRepository;
import com.atlas.payment.repository.PaymentProviderAdjustmentRepository;
import com.atlas.payment.repository.PaymentProviderPullObservationRepository;
import com.atlas.payment.repository.PaymentRecoveryRepository;
import com.atlas.payment.repository.PaymentRefundRepository;
import com.atlas.payment.repository.PaymentWebhookEventRepository;
import com.atlas.payment.service.PayPalPullReconciliationService;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.IdGenerator;

/** pull 전용 idempotency key로 provider pull 관측을 payment 도메인 검증을 거쳐 적용하는 서비스 구현. */
@Service
public class PayPalPullReconciliationServiceImpl implements PayPalPullReconciliationService {
    private final PaymentRefundRepository refunds;
    private final PaymentRecoveryRepository recovery;
    private final PaymentProviderPullObservationRepository observations;
    private final ProviderAdjustmentRecorder adjustments;
    private final TransactionTemplate transactions;
    private final Clock clock;

    public PayPalPullReconciliationServiceImpl(PaymentAttemptRepository attempts,
            PaymentRefundRepository refunds, PaymentProviderAdjustmentRepository providerAdjustments,
            PaymentWebhookEventRepository webhookEvents, PaymentRecoveryRepository recovery,
            PaymentProviderPullObservationRepository observations, TransactionTemplate transactions,
            IdGenerator ids, Clock clock) {
        this.refunds = Objects.requireNonNull(refunds);
        this.recovery = Objects.requireNonNull(recovery);
        this.observations = Objects.requireNonNull(observations);
        this.adjustments = new ProviderAdjustmentRecorder(attempts, refunds, providerAdjustments, webhookEvents, ids);
        this.transactions = Objects.requireNonNull(transactions);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public List<RefundCandidate> pendingRefunds(UUID afterOperationId, int limit) {
        return refunds.listPendingForProviderReconciliation(afterOperationId, limit).stream()
                .map(operation -> new RefundCandidate(operation.refundOperationId(), operation.providerRefundId(),
                        operation.providerAmountMinor(), operation.providerCurrency(), operation.state()))
                .toList();
    }

    @Override
    public PullResult applyRefund(UUID operationId, PayPalRefundSnapshot snapshot, String factsHash) {
        if (operationId == null || snapshot == null || !validHash(factsHash)) return PullResult.ignored();
        return Objects.requireNonNull(transactions.execute(status -> {
            var operation = refunds.findByOperationIdForUpdate(operationId);
            if (operation.isEmpty()) return PullResult.ignored();
            var current = operation.get();
            if (current.providerRefundId() == null || !current.providerRefundId().equals(snapshot.refundId())
                    || current.providerAmountMinor() == null || current.providerCurrency() == null
                    || minorUnits(snapshot.amount()) == null
                    || !current.providerAmountMinor().equals(minorUnits(snapshot.amount()))
                    || !current.providerCurrency().equalsIgnoreCase(snapshot.currency())) {
                return PullResult.ignored();
            }
            PaymentRefundState target = state(snapshot.status());
            if (target == null) return PullResult.ignored();
            if (current.state() == PaymentRefundState.COMPLETED || current.state() == PaymentRefundState.FAILED) {
                return PullResult.ignored();
            }
            Instant now = clock.instant();
            if (!observations.insert("REFUND", snapshot.refundId(), factsHash, now)) {
                return PullResult.duplicateResult();
            }
            refunds.updateResult(operationId, target, snapshot.refundId(), snapshot.status(), now);
            if (target == PaymentRefundState.COMPLETED || target == PaymentRefundState.FAILED) {
                recovery.markRefundForApplication(operationId);
                return new PullResult(false, operationId, null);
            }
            return PullResult.ignored();
        }));
    }

    @Override
    public PullResult applyDispute(PayPalDisputeSnapshot snapshot, String factsHash) {
        if (snapshot == null || snapshot.disputeId() == null || snapshot.disputeId().isBlank()
                || !validHash(factsHash)) return PullResult.ignored();
        return Objects.requireNonNull(transactions.execute(status -> {
            Instant now = clock.instant();
            if (!observations.insert("DISPUTE", snapshot.disputeId(), factsHash, now)) {
                return PullResult.duplicateResult();
            }
            var result = adjustments.recordDisputePull(snapshot, now);
            return result.providerAdjustmentId() == null
                    ? PullResult.ignored()
                    : new PullResult(false, null, result.providerAdjustmentId());
        }));
    }

    private static PaymentRefundState state(String status) {
        return switch (PayPalRefundStatus.fromIgnoringCase(status)) {
            case COMPLETED -> PaymentRefundState.COMPLETED;
            case FAILED -> PaymentRefundState.FAILED;
            case PENDING, CREATED -> PaymentRefundState.PENDING;
            case CANCELLED, DENIED, UNKNOWN -> null;
        };
    }

    private static Long minorUnits(BigDecimal amount) {
        if (amount == null) return null;
        try {
            return amount.movePointRight(2).longValueExact();
        } catch (ArithmeticException invalidMinorUnitAmount) {
            return null;
        }
    }

    private static boolean validHash(String factsHash) {
        return factsHash != null && factsHash.matches("[0-9a-f]{64}");
    }
}

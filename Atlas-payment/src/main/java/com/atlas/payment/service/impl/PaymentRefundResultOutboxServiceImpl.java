package com.atlas.payment.service.impl;

import com.atlas.payment.dto.response.PaymentRefundResultResponse;
import com.atlas.payment.model.PaymentRefundResultStatus;
import com.atlas.payment.persistence.projection.PaymentRefundResultOutboxRow;
import com.atlas.payment.repository.PaymentRefundResultOutboxRepository;
import com.atlas.payment.service.PaymentRefundResultEventPublisher;
import com.atlas.payment.service.PaymentRefundResultOutboxService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class PaymentRefundResultOutboxServiceImpl implements PaymentRefundResultOutboxService {
    private final PaymentRefundResultOutboxRepository outbox;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final Duration retryBase;

    public PaymentRefundResultOutboxServiceImpl(PaymentRefundResultOutboxRepository outbox,
            PlatformTransactionManager transactionManager, Clock clock,
            @Value("${atlas.payment.outbox.relay.retry-base:PT1S}") Duration retryBase) {
        this.outbox = Objects.requireNonNull(outbox);
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.clock = Objects.requireNonNull(clock);
        if (retryBase == null || retryBase.isNegative() || retryBase.isZero()) {
            throw new IllegalArgumentException("refund result event retry base must be positive");
        }
        this.retryBase = retryBase;
    }

    @Override
    public int relay(int batchSize, Duration leaseDuration, PaymentRefundResultEventPublisher publisher) {
        if (batchSize < 1 || leaseDuration == null || leaseDuration.isNegative() || leaseDuration.isZero()) {
            throw new IllegalArgumentException("Invalid refund result event relay settings");
        }
        UUID leaseToken = UUID.randomUUID();
        Instant now = clock.instant();
        List<PaymentRefundResultOutboxRow> batch = transactions.execute(status ->
                outbox.claimDue(leaseToken, now, now.plus(leaseDuration), batchSize));
        if (batch == null || batch.isEmpty()) return 0;
        try {
            publisher.publish(batch.stream().map(PaymentRefundResultOutboxServiceImpl::toResponse).toList());
        } catch (RuntimeException failure) {
            Instant retryAt = retryAt(batch.getFirst().attempts());
            transactions.executeWithoutResult(status -> batch.forEach(row ->
                    outbox.defer(row.refundOperationId(), leaseToken, errorCode(failure), retryAt, clock.instant())));
            throw failure;
        }
        return Boolean.TRUE.equals(transactions.execute(status -> {
            boolean changed = false;
            for (PaymentRefundResultOutboxRow row : batch) {
                if (outbox.markPublished(row.refundOperationId(), leaseToken, clock.instant())) changed = true;
            }
            return changed;
        })) ? batch.size() : 0;
    }

    @Override
    public void markDone(UUID refundOperationId) {
        if (refundOperationId == null) return;
        transactions.executeWithoutResult(status -> outbox.markDone(refundOperationId, clock.instant()));
    }

    @Override
    public long pendingCount() {
        return outbox.pendingCount();
    }

    @Override
    public double oldestPendingAgeSeconds() {
        return outbox.oldestPendingAgeSeconds();
    }

    private Instant retryAt(int attempts) {
        int exponent = Math.min(6, Math.max(0, attempts - 1));
        return clock.instant().plus(retryBase.multipliedBy(1L << exponent));
    }

    private static String errorCode(RuntimeException failure) {
        String code = failure.getClass().getSimpleName().toUpperCase(Locale.ROOT);
        return code.length() > 64 ? code.substring(0, 64) : code;
    }

    private static PaymentRefundResultResponse.Event toResponse(PaymentRefundResultOutboxRow record) {
        return new PaymentRefundResultResponse.Event(record.refundOperationId(), record.attemptId(),
                PaymentRefundResultStatus.valueOf(record.resultStatus()), record.providerRefundId(), record.amountWon(),
                record.currency(), record.aggregateVersion(), record.occurredAt());
    }
}

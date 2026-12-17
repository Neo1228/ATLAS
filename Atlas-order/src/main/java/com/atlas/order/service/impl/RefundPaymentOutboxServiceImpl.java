package com.atlas.order.service.impl;

import com.atlas.order.dto.response.RefundResponse;


import com.atlas.order.persistence.projection.RefundPaymentOutboxRow;
import com.atlas.order.repository.RefundPaymentOutboxRepository;
import com.atlas.order.service.RefundPaymentEventPublisher;
import com.atlas.order.service.RefundPaymentOutboxService;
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
public class RefundPaymentOutboxServiceImpl implements RefundPaymentOutboxService {
    private final RefundPaymentOutboxRepository outbox;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final boolean enabled;
    private final Duration retryBase;

    public RefundPaymentOutboxServiceImpl(RefundPaymentOutboxRepository outbox,
            PlatformTransactionManager transactionManager, Clock clock,
            @Value("${atlas.refund.outbox.enabled:false}") boolean enabled,
            @Value("${atlas.refund.outbox.relay.retry-base:PT1S}") Duration retryBase) {
        this.outbox = Objects.requireNonNull(outbox);
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.clock = Objects.requireNonNull(clock);
        this.enabled = enabled;
        if (retryBase == null || retryBase.isNegative() || retryBase.isZero()) {
            throw new IllegalArgumentException("refund event retry base must be positive");
        }
        this.retryBase = retryBase;
    }

    @Override
    public boolean enabled() {
        return enabled;
    }

    @Override
    public boolean enqueue(UUID refundId, UUID paymentOperationId, UUID orderId, UUID checkoutId, long amountWon,
            String paymentIdempotencyKey, Instant now) {
        if (refundId == null || paymentOperationId == null || orderId == null || amountWon <= 0
                || paymentIdempotencyKey == null || paymentIdempotencyKey.isBlank()) {
            throw new IllegalArgumentException("Invalid refund payment event");
        }
        return Boolean.TRUE.equals(transactions.execute(status -> outbox.enqueue(
                refundId, paymentOperationId, orderId, checkoutId, amountWon, paymentIdempotencyKey, now)));
    }

    @Override
    public int relay(int batchSize, Duration leaseDuration, RefundPaymentEventPublisher publisher) {
        if (batchSize < 1 || leaseDuration == null || leaseDuration.isNegative() || leaseDuration.isZero()) {
            throw new IllegalArgumentException("Invalid refund event relay settings");
        }
        UUID leaseToken = UUID.randomUUID();
        Instant now = clock.instant();
        List<RefundPaymentOutboxRow> batch = transactions.execute(status ->
                outbox.claimDue(leaseToken, now, now.plus(leaseDuration), batchSize));
        if (batch == null || batch.isEmpty()) return 0;
        try {
            publisher.publish(batch.stream().map(RefundPaymentOutboxServiceImpl::toResponse).toList());
        } catch (RuntimeException failure) {
            Instant retryAt = retryAt(batch.getFirst().attempts());
            transactions.executeWithoutResult(status -> batch.forEach(row ->
                    outbox.defer(row.refundId(), leaseToken, errorCode(failure), retryAt, clock.instant())));
            throw failure;
        }
        return Boolean.TRUE.equals(transactions.execute(status -> {
            boolean changed = false;
            for (RefundPaymentOutboxRow row : batch) {
                if (outbox.markPublished(row.refundId(), leaseToken, clock.instant())) changed = true;
            }
            return changed;
        })) ? batch.size() : 0;
    }

    @Override
    public void markDone(UUID refundId) {
        if (refundId == null) return;
        transactions.executeWithoutResult(status -> outbox.markDone(refundId, clock.instant()));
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

    private static RefundResponse.RefundEvent toResponse(RefundPaymentOutboxRow record) {
        return new RefundResponse.RefundEvent(record.refundId(), record.paymentOperationId(), record.orderId(),
                record.checkoutId(), record.amountWon(), record.paymentIdempotencyKey(), record.createdAt());
    }
}

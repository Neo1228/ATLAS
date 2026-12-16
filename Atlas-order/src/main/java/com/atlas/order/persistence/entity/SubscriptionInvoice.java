package com.atlas.order.persistence.entity;

import com.atlas.order.model.SubscriptionInvoiceAction;
import com.atlas.order.model.SubscriptionInvoiceStatus;
import com.atlas.order.persistence.projection.SubscriptionInvoiceAttemptRow;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.UuidGenerator;

@Entity
@Table(name = "subscription_invoice")
public class SubscriptionInvoice {
    @Id
    @Column(name = "invoice_id", nullable = false)
    @GeneratedValue
    @UuidGenerator(style = UuidGenerator.Style.VERSION_7)
    private UUID invoiceId;

    @Column(name = "subscription_id", nullable = false)
    private UUID subscriptionId;

    @Column(name = "period_start", nullable = false)
    private Instant periodStart;

    @Column(name = "period_end", nullable = false)
    private Instant periodEnd;

    @Column(name = "amount_won", nullable = false)
    private long amountWon;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private SubscriptionInvoiceStatus status;

    @Column(name = "attempt_count", nullable = false)
    private int attemptCount;

    @Column(name = "next_attempt_at")
    private Instant nextAttemptAt;

    @Column(name = "failure_code", length = 64)
    private String failureCode;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected SubscriptionInvoice() {
    }

    public SubscriptionInvoice(UUID subscriptionId, Instant periodStart, Instant periodEnd,
            long amountWon, Instant now) {
        this.subscriptionId = subscriptionId;
        this.periodStart = periodStart;
        this.periodEnd = periodEnd;
        this.amountWon = amountWon;
        this.status = SubscriptionInvoiceStatus.OPEN;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public UUID invoiceId() { return invoiceId; }
    public UUID subscriptionId() { return subscriptionId; }
    public Instant periodStart() { return periodStart; }
    public Instant periodEnd() { return periodEnd; }
    public long amountWon() { return amountWon; }
    public SubscriptionInvoiceStatus status() { return status; }
    public int attemptCount() { return attemptCount; }
    public Instant nextAttemptAt() { return nextAttemptAt; }
    public String failureCode() { return failureCode; }

    /** 결과 키를 점유하기 전에는 관리 중인 엔티티를 바꾸지 않는다. */
    public SubscriptionInvoiceAttemptRow paidResult() {
        return new SubscriptionInvoiceAttemptRow(SubscriptionInvoiceAction.PAID, null, SubscriptionInvoiceStatus.PAID,
                attemptCount, null, failureCode);
    }

    public SubscriptionInvoiceAttemptRow failureResult(String code, Instant retryAt, int maxAttempts) {
        int count = attemptCount + 1;
        boolean exhausted = count >= maxAttempts;
        return new SubscriptionInvoiceAttemptRow(SubscriptionInvoiceAction.FAILED, code,
                exhausted ? SubscriptionInvoiceStatus.FAILED : SubscriptionInvoiceStatus.OPEN,
                count, exhausted ? null : retryAt, code);
    }

    public void applyResult(SubscriptionInvoiceAttemptRow result, Instant now) {
        this.status = result.statusAfter();
        this.attemptCount = result.countAfter();
        this.nextAttemptAt = result.nextAttemptAfter();
        this.failureCode = result.failureCodeAfter();
        this.updatedAt = now;
    }

    public void markPaid(Instant now) {
        applyResult(paidResult(), now);
    }

    public void recordFailure(String code, Instant nextAttemptAt, int maxAttempts, Instant now) {
        applyResult(failureResult(code, nextAttemptAt, maxAttempts), now);
    }
}

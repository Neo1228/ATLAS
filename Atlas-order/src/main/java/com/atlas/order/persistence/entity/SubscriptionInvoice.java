package com.atlas.order.persistence.entity;

import com.atlas.order.model.SubscriptionInvoiceStatus;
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

    public void markPaid(Instant now) {
        this.status = SubscriptionInvoiceStatus.PAID;
        this.nextAttemptAt = null;
        this.updatedAt = now;
    }

    public void recordFailure(String code, Instant nextAttemptAt, int maxAttempts, Instant now) {
        this.attemptCount++;
        this.failureCode = code;
        this.updatedAt = now;
        if (this.attemptCount >= maxAttempts) {
            this.status = SubscriptionInvoiceStatus.FAILED;
            this.nextAttemptAt = null;
        } else {
            this.nextAttemptAt = nextAttemptAt;
        }
    }
}

package com.atlas.order.persistence.entity;

import com.atlas.order.model.SubscriptionStatus;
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
@Table(name = "subscription")
public class Subscription {
    @Id
    @Column(name = "subscription_id", nullable = false)
    @GeneratedValue
    @UuidGenerator(style = UuidGenerator.Style.VERSION_7)
    private UUID subscriptionId;

    @Column(name = "plan_id", nullable = false)
    private UUID planId;

    @Column(name = "seller_id", nullable = false)
    private UUID sellerId;

    @Column(name = "sku_id", nullable = false, length = 128)
    private String skuId;

    @Column(name = "buyer_ref", nullable = false, length = 256)
    private String buyerRef;

    @Column(name = "quantity", nullable = false)
    private int quantity;

    @Column(name = "unit_amount_won", nullable = false)
    private long unitAmountWon;

    @Column(name = "billing_interval_days", nullable = false)
    private int billingIntervalDays;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private SubscriptionStatus status;

    @Column(name = "current_period_start", nullable = false)
    private Instant currentPeriodStart;

    @Column(name = "current_period_end", nullable = false)
    private Instant currentPeriodEnd;

    @Column(name = "next_billing_at", nullable = false)
    private Instant nextBillingAt;

    @Column(name = "failed_payment_count", nullable = false)
    private int failedPaymentCount;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Subscription() {
    }

    public Subscription(UUID planId, UUID sellerId, String skuId, String buyerRef, int quantity,
            long unitAmountWon, int billingIntervalDays, Instant now) {
        this.planId = planId;
        this.sellerId = sellerId;
        this.skuId = skuId;
        this.buyerRef = buyerRef;
        this.quantity = quantity;
        this.unitAmountWon = unitAmountWon;
        this.billingIntervalDays = billingIntervalDays;
        this.status = SubscriptionStatus.ACTIVE;
        this.currentPeriodStart = now;
        this.currentPeriodEnd = now.plusSeconds((long) billingIntervalDays * 86_400);
        this.nextBillingAt = currentPeriodEnd;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public UUID subscriptionId() { return subscriptionId; }
    public UUID planId() { return planId; }
    public UUID sellerId() { return sellerId; }
    public String skuId() { return skuId; }
    public String buyerRef() { return buyerRef; }
    public int quantity() { return quantity; }
    public long unitAmountWon() { return unitAmountWon; }
    public int billingIntervalDays() { return billingIntervalDays; }
    public SubscriptionStatus status() { return status; }
    public Instant currentPeriodStart() { return currentPeriodStart; }
    public Instant currentPeriodEnd() { return currentPeriodEnd; }
    public Instant nextBillingAt() { return nextBillingAt; }
    public int failedPaymentCount() { return failedPaymentCount; }

    public void pause(Instant now) {
        this.status = SubscriptionStatus.PAUSED;
        this.updatedAt = now;
    }

    public void resume(Instant now) {
        this.status = SubscriptionStatus.ACTIVE;
        this.currentPeriodStart = now;
        this.currentPeriodEnd = now.plusSeconds((long) billingIntervalDays * 86_400);
        this.nextBillingAt = currentPeriodEnd;
        this.updatedAt = now;
    }

    /** 다음 결제만 건너뛴다. 기간과 다음 결제 시각은 한 주기 전진한다. */
    public void skipNext(Instant now) {
        this.currentPeriodStart = currentPeriodEnd;
        this.currentPeriodEnd = currentPeriodEnd.plusSeconds((long) billingIntervalDays * 86_400);
        this.nextBillingAt = currentPeriodEnd;
        this.updatedAt = now;
    }

    public void cancel(Instant now) {
        this.status = SubscriptionStatus.CANCELLED;
        this.updatedAt = now;
    }

    public void advanceBillingPeriod(Instant now) {
        this.currentPeriodStart = currentPeriodEnd;
        this.currentPeriodEnd = currentPeriodEnd.plusSeconds((long) billingIntervalDays * 86_400);
        this.nextBillingAt = currentPeriodEnd;
        this.updatedAt = now;
    }

    /** 지난 청구서의 결과는 구매자가 선택한 해지·일시정지를 해제하지 않는다. */
    public void applyDunningSummary(int maxFailures, boolean hasFailed, Instant now) {
        this.failedPaymentCount = maxFailures;
        if (status != SubscriptionStatus.CANCELLED && status != SubscriptionStatus.PAUSED) {
            this.status = hasFailed ? SubscriptionStatus.PAST_DUE : SubscriptionStatus.ACTIVE;
        }
        this.updatedAt = now;
    }

    public void markPaymentFailed(int failureThreshold, Instant now) {
        this.failedPaymentCount++;
        if (this.failedPaymentCount >= failureThreshold) {
            this.status = SubscriptionStatus.PAST_DUE;
        }
        this.updatedAt = now;
    }

    public void markPaymentRecovered(Instant now) {
        this.failedPaymentCount = 0;
        if (this.status == SubscriptionStatus.PAST_DUE) {
            this.status = SubscriptionStatus.ACTIVE;
        }
        this.updatedAt = now;
    }
}

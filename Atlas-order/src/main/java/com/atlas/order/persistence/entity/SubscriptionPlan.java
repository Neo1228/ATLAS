package com.atlas.order.persistence.entity;

import com.atlas.order.model.SubscriptionPlanStatus;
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
@Table(name = "subscription_plan")
public class SubscriptionPlan {
    @Id
    @Column(name = "plan_id", nullable = false)
    @GeneratedValue
    @UuidGenerator(style = UuidGenerator.Style.VERSION_7)
    private UUID planId;

    @Column(name = "seller_id", nullable = false)
    private UUID sellerId;

    @Column(name = "sku_id", nullable = false, length = 128)
    private String skuId;

    @Column(name = "name", nullable = false, length = 120)
    private String name;

    @Column(name = "amount_won", nullable = false)
    private long amountWon;

    @Column(name = "billing_interval_days", nullable = false)
    private int billingIntervalDays;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private SubscriptionPlanStatus status;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected SubscriptionPlan() {
    }

    public SubscriptionPlan(UUID sellerId, String skuId, String name, long amountWon,
            int billingIntervalDays, Instant now) {
        this.sellerId = sellerId;
        this.skuId = skuId;
        this.name = name;
        this.amountWon = amountWon;
        this.billingIntervalDays = billingIntervalDays;
        this.status = SubscriptionPlanStatus.ACTIVE;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public UUID planId() { return planId; }
    public UUID sellerId() { return sellerId; }
    public String skuId() { return skuId; }
    public String name() { return name; }
    public long amountWon() { return amountWon; }
    public int billingIntervalDays() { return billingIntervalDays; }
    public SubscriptionPlanStatus status() { return status; }

    public void deactivate(Instant now) {
        this.status = SubscriptionPlanStatus.INACTIVE;
        this.updatedAt = now;
    }

    public void update(long amountWon, int billingIntervalDays, Instant now) {
        this.amountWon = amountWon;
        this.billingIntervalDays = billingIntervalDays;
        this.updatedAt = now;
    }
}

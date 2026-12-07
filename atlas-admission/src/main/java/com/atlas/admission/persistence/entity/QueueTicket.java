package com.atlas.admission.persistence.entity;

import com.atlas.admission.model.TicketStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;
import org.hibernate.annotations.UuidGenerator;

@Entity
@Table(name = "admission_ticket", uniqueConstraints = {
        @UniqueConstraint(name = "admission_ticket_seller_sku_sequence_unique", columnNames = {"seller_id", "sku_id", "sequence"}),
        @UniqueConstraint(name = "admission_ticket_idempotency_unique", columnNames = {"campaign_id", "idempotency_key"})
})
public class QueueTicket {
    @Id
    @Column(name = "ticket_id", nullable = false)
    @GeneratedValue
    @UuidGenerator(style = UuidGenerator.Style.VERSION_7)
    @Getter
    private UUID ticketId;

    /** Campaign ticket은 Campaign ID, Campaign 없이 발급한 hot SKU ticket은 null이다(ADR-0124). */
    @Column(name = "campaign_id")
    @Getter
    private UUID campaignId;

    @Column(name = "seller_id", nullable = false)
    @Getter
    private UUID sellerId;

    @Column(name = "sku_id", nullable = false, length = 128)
    @Getter
    private String skuId;

    @Column(name = "buyer_ref", nullable = false, length = 256)
    @Getter
    private String buyerRef;

    @Column(name = "idempotency_key", nullable = false, length = 256)
    @Getter
    private String idempotencyKey;

    @Column(name = "sequence", nullable = false)
    @Getter
    private long sequence;

    /** 0 = 이번 queue wave에서 아직 slot을 받지 않은 구매자, 1 = 이미 받은 구매자. 작을수록 먼저 승격한다(ADR-0132). */
    @Column(name = "buyer_priority", nullable = false)
    @Getter
    private short buyerPriority;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    @Getter
    private TicketStatus status;

    @Column(name = "expires_at")
    @Getter
    private Instant expiresAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "checkout_slot_acquired_at")
    private Instant checkoutSlotAcquiredAt;

    @Column(name = "checkout_slot_held", nullable = false)
    @Getter
    private boolean checkoutSlotHeld;

    /** checkout이 시작돼 주문이 만들어진 시각. 값이 있는 ticket은 주문 조회가 읽으므로 정리 대상이 아니다(ADR-0088). */
    @Column(name = "checkout_started_at")
    private Instant checkoutStartedAt;

    protected QueueTicket() { }

    public QueueTicket(UUID campaignId, UUID sellerId, String skuId, String buyerRef, String idempotencyKey,
            long sequence, short buyerPriority, TicketStatus status, Instant expiresAt, Instant createdAt,
            Instant checkoutSlotAcquiredAt, boolean checkoutSlotHeld) {
        this.campaignId = campaignId;
        this.sellerId = sellerId;
        this.skuId = skuId;
        this.buyerRef = buyerRef;
        this.idempotencyKey = idempotencyKey;
        this.sequence = sequence;
        this.buyerPriority = buyerPriority;
        this.status = status;
        this.expiresAt = expiresAt;
        this.createdAt = createdAt;
        this.checkoutSlotAcquiredAt = checkoutSlotAcquiredAt;
        this.checkoutSlotHeld = checkoutSlotHeld;
    }

    public void setStatus(TicketStatus status) { this.status = status; }
    public void setExpiresAt(Instant expiresAt) { this.expiresAt = expiresAt; }
    public void setCheckoutSlotHeld(boolean checkoutSlotHeld) { this.checkoutSlotHeld = checkoutSlotHeld; }
}

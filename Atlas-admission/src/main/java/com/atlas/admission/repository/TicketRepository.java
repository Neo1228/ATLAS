package com.atlas.admission.repository;

import com.atlas.admission.model.TicketStatus;
import com.atlas.admission.persistence.entity.QueueTicket;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TicketRepository extends JpaRepository<QueueTicket, UUID> {
    Optional<QueueTicket> findByCampaignIdAndTicketId(UUID campaignId, UUID ticketId);
    Optional<QueueTicket> findByCampaignIdAndIdempotencyKey(UUID campaignId, String idempotencyKey);
    boolean existsByCampaignIdAndTicketIdAndSkuIdAndBuyerRef(UUID campaignId, UUID ticketId, String skuId, String buyerRef);

    /** Campaign이 없는 Seller-SKU 범위 ticket. */
    Optional<QueueTicket> findBySellerIdAndSkuIdAndTicketId(UUID sellerId, String skuId, UUID ticketId);

    Optional<QueueTicket> findBySellerIdAndSkuIdAndIdempotencyKeyAndCampaignIdIsNull(
            UUID sellerId, String skuId, String idempotencyKey);

    boolean existsBySellerIdAndSkuIdAndTicketIdAndBuyerRefAndCampaignIdIsNull(
            UUID sellerId, String skuId, UUID ticketId, String buyerRef);

    /**
     * Seller-SKU counter 행 잠금 안에서 부른다. {@code checkout_slot_held}는 두 checkout 상태와 같다는 CHECK 제약
     * ({@code admission_ticket_slot_status_consistent})이 있으므로 상태 조건을 함께 걸어 V4 부분 인덱스로 살아 있는 ticket만
     * 읽는다. 상태 조건이 없으면 그 SKU에 남은 종료 ticket 이력 전체를 읽었다(EXP-115 H7: 보존 ticket 7,937개에서 4,115 → 2 버퍼).
     */
    @Query(value = "SELECT count(*) FROM admission_ticket WHERE seller_id = :sellerId AND sku_id = :skuId"
            + " AND checkout_slot_held AND status IN ('CHECKOUT_ACTIVE', 'CHECKOUT_STARTED')", nativeQuery = true)
    long countBySellerIdAndSkuIdAndCheckoutSlotHeldTrue(@Param("sellerId") UUID sellerId, @Param("skuId") String skuId);

    @Query("select t.ticketId from QueueTicket t where t.sellerId = :sellerId and t.skuId = :skuId and t.status = :status and t.expiresAt > :now order by t.buyerPriority, t.sequence")
    List<UUID> findWaitingForSellerSku(@Param("sellerId") UUID sellerId, @Param("skuId") String skuId,
            @Param("status") TicketStatus status, @Param("now") Instant now, Pageable pageable);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update QueueTicket t set t.status = :status, t.expiresAt = null, t.checkoutStartedAt = :startedAt where t.campaignId = :campaignId and t.ticketId = :ticketId")
    int markCheckoutStarted(@Param("campaignId") UUID campaignId, @Param("ticketId") UUID ticketId,
            @Param("status") TicketStatus status, @Param("startedAt") Instant startedAt);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update QueueTicket t set t.status = :status, t.checkoutSlotHeld = false, t.expiresAt = null where t.campaignId = :campaignId and t.ticketId = :ticketId")
    int releaseSlot(@Param("campaignId") UUID campaignId, @Param("ticketId") UUID ticketId,
            @Param("status") TicketStatus status);

    /** Campaign 없이 발급한 Seller-SKU 범위 ticket의 상태 전이. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update QueueTicket t set t.status = :status, t.expiresAt = null, t.checkoutStartedAt = :startedAt where t.ticketId = :ticketId and t.campaignId is null")
    int markHotSkuCheckoutStarted(@Param("ticketId") UUID ticketId,
            @Param("status") TicketStatus status, @Param("startedAt") Instant startedAt);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update QueueTicket t set t.status = :status, t.checkoutSlotHeld = false, t.expiresAt = null where t.ticketId = :ticketId and t.campaignId is null")
    int releaseHotSkuSlot(@Param("ticketId") UUID ticketId, @Param("status") TicketStatus status);

    /** 종료됐고 checkout을 시작한 적 없는 오래된 ticket 후보. 주문 참조는 호출자가 다른 module 계약으로 걸러낸다. */
    @Query(value = "SELECT ticket_id FROM admission_ticket WHERE status IN ('EXPIRED', 'CHECKOUT_FAILED')"
            + " AND checkout_started_at IS NULL AND created_at < :createdBefore"
            + " ORDER BY created_at, ticket_id LIMIT :limit", nativeQuery = true)
    List<UUID> findTombstoneCandidates(@Param("createdBefore") Instant createdBefore, @Param("limit") int limit);

    /** 후보 조건을 삭제 시점에 다시 확인하고, 잠긴 행은 건너뛴다. */
    @Modifying
    @Query(value = "DELETE FROM admission_ticket WHERE ticket_id IN ("
            + "SELECT ticket_id FROM admission_ticket WHERE ticket_id IN (:ticketIds)"
            + " AND status IN ('EXPIRED', 'CHECKOUT_FAILED') AND checkout_started_at IS NULL"
            + " FOR UPDATE SKIP LOCKED)", nativeQuery = true)
    int deleteTombstones(@Param("ticketIds") Collection<UUID> ticketIds);
}

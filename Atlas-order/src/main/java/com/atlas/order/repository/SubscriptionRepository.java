package com.atlas.order.repository;

import com.atlas.order.model.SubscriptionStatus;
import com.atlas.order.persistence.entity.Subscription;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SubscriptionRepository extends JpaRepository<Subscription, UUID> {
    List<Subscription> findByBuyerRefOrderByCreatedAtDesc(String buyerRef);
    Optional<Subscription> findBySubscriptionIdAndBuyerRef(UUID subscriptionId, String buyerRef);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from Subscription s where s.subscriptionId = :id and s.buyerRef = :buyer")
    Optional<Subscription> findOwnedForUpdate(@Param("id") UUID id, @Param("buyer") String buyer);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from Subscription s where s.subscriptionId = :id")
    Optional<Subscription> findForUpdate(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from Subscription s where s.status = :status and s.nextBillingAt <= :now"
            + " order by s.nextBillingAt, s.subscriptionId")
    List<Subscription> findDueForBilling(@Param("status") SubscriptionStatus status, @Param("now") Instant now,
            Pageable pageable);
}

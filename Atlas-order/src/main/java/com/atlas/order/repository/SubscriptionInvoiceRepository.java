package com.atlas.order.repository;

import com.atlas.order.persistence.entity.SubscriptionInvoice;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface SubscriptionInvoiceRepository extends JpaRepository<SubscriptionInvoice, UUID> {
    @Query("select i.subscriptionId from SubscriptionInvoice i where i.invoiceId = :id")
    Optional<UUID> findParentId(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from SubscriptionInvoice i where i.invoiceId = :id and i.subscriptionId = :parent")
    Optional<SubscriptionInvoice> findForUpdate(@Param("id") UUID id, @Param("parent") UUID parent);

    Optional<SubscriptionInvoice> findBySubscriptionIdAndPeriodStart(UUID subscriptionId, Instant periodStart);
    List<SubscriptionInvoice> findBySubscriptionIdOrderByPeriodStartDesc(UUID subscriptionId);
}

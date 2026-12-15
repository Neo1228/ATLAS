package com.atlas.order.repository;

import com.atlas.order.persistence.entity.SubscriptionInvoice;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SubscriptionInvoiceRepository extends JpaRepository<SubscriptionInvoice, UUID> {
    Optional<SubscriptionInvoice> findBySubscriptionIdAndPeriodStart(UUID subscriptionId, Instant periodStart);
    List<SubscriptionInvoice> findBySubscriptionIdOrderByPeriodStartDesc(UUID subscriptionId);
}

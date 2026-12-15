package com.atlas.order.repository;

import com.atlas.order.model.SubscriptionPlanStatus;
import com.atlas.order.persistence.entity.SubscriptionPlan;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SubscriptionPlanRepository extends JpaRepository<SubscriptionPlan, UUID> {
    List<SubscriptionPlan> findBySellerIdAndStatusOrderByCreatedAtDesc(UUID sellerId, SubscriptionPlanStatus status);
    Optional<SubscriptionPlan> findByPlanIdAndSellerId(UUID planId, UUID sellerId);
}

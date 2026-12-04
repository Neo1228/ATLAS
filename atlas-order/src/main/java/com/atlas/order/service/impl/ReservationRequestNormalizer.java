package com.atlas.order.service.impl;

import com.atlas.order.dto.request.LocationReservationRequest.Item;
import com.atlas.order.dto.request.LocationReservationRequest.LocationAllocation;
import com.atlas.order.exception.OrderException;
import com.atlas.order.persistence.projection.ReservationWorkflowItemRecord;
import com.atlas.order.persistence.projection.ReservationWorkflowLocationPlan;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

final class ReservationRequestNormalizer {
    private static final Pattern SKU_IDENTIFIER = Pattern.compile("[A-Za-z0-9._-]{1,96}");

    private ReservationRequestNormalizer() {
    }

    static void validateIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
            throw invalid("Idempotency-Key must contain between 1 and 128 characters");
        }
    }

    static List<ReservationWorkflowLocationPlan> normalize(List<LocationAllocation> allocations) {
        if (allocations == null || allocations.isEmpty()) {
            throw invalid("At least one fulfillment location is required");
        }
        Map<UUID, TreeMap<UUID, TreeMap<String, Integer>>> grouped = new TreeMap<>();
        for (LocationAllocation allocation : allocations) {
            if (allocation == null || allocation.fulfillmentLocationId() == null
                    || allocation.items() == null || allocation.items().isEmpty()) {
                throw invalid("Each fulfillment location allocation must contain items");
            }
            for (Item item : allocation.items()) {
                if (item == null || item.sellerId() == null || item.skuId() == null
                        || !SKU_IDENTIFIER.matcher(item.skuId()).matches() || item.quantity() < 1) {
                    throw invalid("Seller, SKU, and positive quantity are required");
                }
                try {
                    grouped.computeIfAbsent(allocation.fulfillmentLocationId(), ignored -> new TreeMap<>())
                            .computeIfAbsent(item.sellerId(), ignored -> new TreeMap<>())
                            .merge(item.skuId(), item.quantity(), Math::addExact);
                } catch (ArithmeticException exception) {
                    throw invalid("Aggregated inventory quantity is out of range");
                }
            }
        }
        List<ReservationWorkflowLocationPlan> plans = new ArrayList<>(grouped.size());
        grouped.forEach((locationId, sellerItems) -> {
            List<ReservationWorkflowItemRecord> items = new ArrayList<>();
            sellerItems.forEach((sellerId, skuItems) -> skuItems.forEach((skuId, quantity) ->
                    items.add(new ReservationWorkflowItemRecord(sellerId, skuId, quantity))));
            plans.add(new ReservationWorkflowLocationPlan(locationId, List.copyOf(items)));
        });
        return List.copyOf(plans);
    }

    private static OrderException invalid(String message) {
        return new OrderException(OrderException.Code.INVALID_REQUEST, message);
    }
}

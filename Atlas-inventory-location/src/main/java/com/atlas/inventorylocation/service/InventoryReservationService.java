package com.atlas.inventorylocation.service;

import com.atlas.inventorylocation.dto.request.LocationRequest;
import com.atlas.inventorylocation.dto.request.LocationRequest.Reservation.Item;
import com.atlas.inventorylocation.dto.response.LocationResponse;
import java.util.List;
import java.util.UUID;

/** 위치 재고 예약·취소·claim·만료의 공개 계약. */
public interface InventoryReservationService {
    LocationResponse.Stock setInitialCapacity(UUID fulfillmentLocationId, UUID sellerId, String skuId,
            LocationRequest.Stock request);

    LocationResponse.Stock findStock(UUID fulfillmentLocationId, UUID sellerId, String skuId);

    long availableStock(UUID fulfillmentLocationId, UUID sellerId, String skuId);

    LocationResponse.Reservation reserve(UUID fulfillmentLocationId, String idempotencyKey,
            LocationRequest.Reservation request);

    LocationResponse.Reservation cancel(UUID fulfillmentLocationId, String idempotencyKey,
            LocationRequest.Cancellation request);

    LocationResponse.Reservation findReservation(UUID fulfillmentLocationId, UUID reservationId);

    LocationResponse.Reservation claim(UUID fulfillmentLocationId, UUID reservationId);

    LocationResponse.Reservation restore(UUID fulfillmentLocationId, UUID reservationId);

    LocationResponse.Reservation restock(UUID fulfillmentLocationId, UUID reservationId, String restockKey,
            List<Item> requestedItems);

    LocationResponse.Reservation release(UUID fulfillmentLocationId, UUID reservationId);

    int expireDue(int limit);
}

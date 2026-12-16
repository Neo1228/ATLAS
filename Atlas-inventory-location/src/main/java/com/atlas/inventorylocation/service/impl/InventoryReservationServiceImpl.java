package com.atlas.inventorylocation.service.impl;

import com.atlas.inventorylocation.dto.request.LocationRequest.Reservation.Item;
import com.atlas.inventorylocation.service.InventoryReservationService;
import com.atlas.inventorylocation.dto.request.LocationRequest;
import com.atlas.inventorylocation.dto.response.LocationResponse;
import com.atlas.inventorylocation.exception.InventoryLocationException;
import com.atlas.inventorylocation.model.LocationReservationStatus;
import com.atlas.inventorylocation.persistence.projection.LocationProjections.LocationReservationItemRecord;
import com.atlas.inventorylocation.persistence.projection.LocationProjections.LocationReservationRecord;
import com.atlas.inventorylocation.persistence.projection.LocationProjections.LocationStockRecord;
import com.atlas.inventorylocation.repository.InventoryReservationRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class InventoryReservationServiceImpl implements InventoryReservationService {
    private static final Pattern SKU_IDENTIFIER = Pattern.compile("[A-Za-z0-9._-]{1,96}");

    private final InventoryReservationRepository repository;
    private final Clock clock;
    private final Duration reservationTtl;
    private final UUID ownedFulfillmentLocationId;

    public InventoryReservationServiceImpl(InventoryReservationRepository repository, Clock clock,
            @Value("${inventory.reservation-ttl:PT2M}") Duration reservationTtl,
            @Value("${inventory.fulfillment-location-id}") UUID ownedFulfillmentLocationId) {
        this.repository = repository;
        this.clock = clock;
        this.reservationTtl = reservationTtl;
        this.ownedFulfillmentLocationId = ownedFulfillmentLocationId;
        if (reservationTtl.isNegative() || reservationTtl.isZero()) {
            throw new IllegalArgumentException("Reservation TTL must be positive");
        }
    }

    @Transactional
    public LocationResponse.Stock setInitialCapacity(UUID fulfillmentLocationId, UUID sellerId, String skuId,
            LocationRequest.Stock request) {
        validateLocation(fulfillmentLocationId);
        validateSku(skuId);
        if (sellerId == null || request == null || request.sellerId() == null || !sellerId.equals(request.sellerId())) {
            throw invalid("Path seller id must match request seller id");
        }
        if (request.initialCapacity() < 0) throw invalid("Initial capacity must be non-negative");
        if (repository.setInitialCapacity(fulfillmentLocationId, sellerId, skuId, request.initialCapacity()) != 1) {
            throw new InventoryLocationException(InventoryLocationException.Code.INVALID_STATE,
                    "Stock cannot be reset while units are reserved or claimed");
        }
        return stockResponse(repository.findStock(fulfillmentLocationId, sellerId, skuId));
    }

    @Transactional(readOnly = true)
    public LocationResponse.Stock findStock(UUID fulfillmentLocationId, UUID sellerId, String skuId) {
        validateLocation(fulfillmentLocationId);
        if (sellerId == null) throw invalid("Seller id is required");
        validateSku(skuId);
        LocationStockRecord stock = repository.findStock(fulfillmentLocationId, sellerId, skuId);
        if (stock == null) throw notFound("Stock not found");
        return stockResponse(stock);
    }
    /** 라우팅용 조회. 없는 판매자·SKU pool은 0으로 보고, 알 수 없는 location은 계속 NOT_FOUND다. */
    @Transactional(readOnly = true)
    public long availableStock(UUID fulfillmentLocationId, UUID sellerId, String skuId) {
        validateLocation(fulfillmentLocationId);
        if (sellerId == null) throw invalid("Seller id is required");
        validateSku(skuId);
        LocationStockRecord stock = repository.findStock(fulfillmentLocationId, sellerId, skuId);
        return stock == null ? 0 : stock.availableQuantity();
    }

    @Transactional
    public LocationResponse.Reservation reserve(UUID fulfillmentLocationId, String idempotencyKey,
            LocationRequest.Reservation request) {
        validateLocation(fulfillmentLocationId);
        validateIdempotencyKey(idempotencyKey);
        if (request == null || request.orderId() == null) throw invalid("Order id is required");
        List<LocationReservationItemRecord> items = normalize(request.items());
        Instant now = clock.instant();
        Instant expiresAt = now.plus(reservationTtl);
        UUID reservationId = UUID.randomUUID();
        int inserted = repository.insertReservation(reservationId, fulfillmentLocationId, request.orderId(),
                idempotencyKey, now, expiresAt);
        if (inserted == 0) {
            LocationReservationRecord prior = repository.findByIdempotencyKeyForUpdate(
                    fulfillmentLocationId, idempotencyKey);
            if (prior == null) throw new IllegalStateException("Conflicting reservation disappeared");
            if (!prior.orderId().equals(request.orderId())) {
                throw new InventoryLocationException(InventoryLocationException.Code.IDEMPOTENCY_CONFLICT,
                        "Idempotency key was used for a different order");
            }
            if (prior.status() == LocationReservationStatus.CANCELLED) {
                throw new InventoryLocationException(InventoryLocationException.Code.RESERVATION_CANCELLED,
                        "Reservation key was cancelled before or after reserve");
            }
            if (!sameItems(prior.items(), items)) {
                throw new InventoryLocationException(InventoryLocationException.Code.IDEMPOTENCY_CONFLICT,
                        "Idempotency key was used for different reservation facts");
            }
            return response(prior, true);
        }

        // 재고 행 UPDATE는 마지막에 둔다. 이 UPDATE가 잡는 row lock을 commit까지 최소 시간만 유지해
        // 같은 SKU의 동시 예약이 item insert·재조회 뒤에 직렬화되지 않게 한다.
        for (LocationReservationItemRecord item : items) {
            repository.insertItem(reservationId, item.sellerId(), item.skuId(), item.quantity());
        }
        for (LocationReservationItemRecord item : items) {
            if (repository.reserveAvailable(fulfillmentLocationId, item.sellerId(), item.skuId(), item.quantity()) != 1) {
                throw new InventoryLocationException(InventoryLocationException.Code.INSUFFICIENT_STOCK,
                        "Insufficient available stock for SKU " + item.skuId());
            }
        }
        List<LocationResponse.Reservation.Item> responseItems = items.stream()
                .map(item -> new LocationResponse.Reservation.Item(item.sellerId(), item.skuId(), item.quantity()))
                .toList();
        return new LocationResponse.Reservation(reservationId, fulfillmentLocationId, request.orderId(), idempotencyKey,
                LocationReservationStatus.RESERVED, responseItems, now, expiresAt, false);
    }

    @Transactional
    public LocationResponse.Reservation cancel(UUID fulfillmentLocationId, String idempotencyKey,
            LocationRequest.Cancellation request) {
        validateLocation(fulfillmentLocationId);
        validateIdempotencyKey(idempotencyKey);
        if (request == null || request.orderId() == null) throw invalid("Order id is required");
        LocationReservationRecord reservation = repository.findByIdempotencyKeyForUpdate(
                fulfillmentLocationId, idempotencyKey);
        if (reservation == null) {
            Instant now = clock.instant();
            UUID tombstoneId = UUID.randomUUID();
            int inserted = repository.insertCancellationTombstone(tombstoneId, fulfillmentLocationId,
                    request.orderId(), idempotencyKey, now, now.plus(reservationTtl));
            if (inserted == 1) {
                LocationReservationRecord tombstone = repository.find(fulfillmentLocationId, tombstoneId);
                if (tombstone == null) throw new IllegalStateException("Cancellation tombstone disappeared");
                return response(tombstone, false);
            }
            reservation = repository.findByIdempotencyKeyForUpdate(fulfillmentLocationId, idempotencyKey);
            if (reservation == null) throw new IllegalStateException("Concurrent reservation disappeared");
        }
        if (!reservation.orderId().equals(request.orderId())) {
            throw new InventoryLocationException(InventoryLocationException.Code.IDEMPOTENCY_CONFLICT,
                    "Idempotency key was used for a different order");
        }
        if (reservation.status() == LocationReservationStatus.CANCELLED
                || reservation.status() == LocationReservationStatus.RELEASED
                || reservation.status() == LocationReservationStatus.EXPIRED) {
            return response(reservation, true);
        }
        if (reservation.status() != LocationReservationStatus.RESERVED) {
            throw invalidState("Claimed stock cannot be cancelled; use the refund workflow");
        }
        for (LocationReservationItemRecord item : reservation.items()) {
            if (repository.releaseReserved(fulfillmentLocationId, item.sellerId(), item.skuId(), item.quantity()) != 1) {
                throw new IllegalStateException("Reserved stock is inconsistent with its reservation");
            }
        }
        transition(reservation.reservationId(), LocationReservationStatus.CANCELLED);
        return response(requireForUpdate(fulfillmentLocationId, reservation.reservationId()), false);
    }


    @Transactional(readOnly = true)
    public LocationResponse.Reservation findReservation(UUID fulfillmentLocationId, UUID reservationId) {
        validateLocation(fulfillmentLocationId);
        LocationReservationRecord reservation = repository.find(fulfillmentLocationId, reservationId);
        if (reservation == null) throw notFound("Reservation not found");
        return response(reservation, false);
    }

    @Transactional
    public LocationResponse.Reservation claim(UUID fulfillmentLocationId, UUID reservationId) {
        validateLocation(fulfillmentLocationId);
        LocationReservationRecord reservation = requireForUpdate(fulfillmentLocationId, reservationId);
        if (reservation.status() == LocationReservationStatus.CLAIMED) return response(reservation, true);
        if (reservation.status() != LocationReservationStatus.RESERVED) {
            throw invalidState("Only reserved stock can be claimed");
        }
        if (!reservation.expiresAt().isAfter(clock.instant())) {
            throw new InventoryLocationException(InventoryLocationException.Code.RESERVATION_EXPIRED,
                    "Reservation has expired");
        }
        for (LocationReservationItemRecord item : reservation.items()) {
            if (repository.claimReserved(fulfillmentLocationId, item.sellerId(), item.skuId(), item.quantity()) != 1) {
                throw new IllegalStateException("Reserved stock is inconsistent with its reservation");
            }
        }
        transition(reservation.reservationId(), LocationReservationStatus.CLAIMED);
        return response(requireForUpdate(fulfillmentLocationId, reservationId), false);
    }

    /**
     * 결제 매입이 확정되지 않은 claim을 되돌린다. claim 뒤 매입 거절·취소가 발생하면 판매되지 않은
     * 재고를 다시 판매 가능 수량으로 돌려야 하므로 CLAIMED만 RELEASED로 전이한다. 반복 호출은 멱등이다.
     */
    @Transactional
    public LocationResponse.Reservation restore(UUID fulfillmentLocationId, UUID reservationId) {
        validateLocation(fulfillmentLocationId);
        LocationReservationRecord reservation = requireForUpdate(fulfillmentLocationId, reservationId);
        if (reservation.status() == LocationReservationStatus.RELEASED) return response(reservation, true);
        if (reservation.status() != LocationReservationStatus.CLAIMED) {
            throw invalidState("Only claimed stock can be restored");
        }
        for (LocationReservationItemRecord item : reservation.items()) {
            if (repository.restockedQuantity(reservationId, item.sellerId(), item.skuId()) > 0) {
                throw invalidState("Partially restocked reservations cannot be restored as a whole");
            }
        }
        for (LocationReservationItemRecord item : reservation.items()) {
            if (repository.restoreClaimed(fulfillmentLocationId, item.sellerId(), item.skuId(), item.quantity()) != 1) {
                throw new IllegalStateException("Claimed stock is inconsistent with its reservation");
            }
        }
        if (repository.transitionClaimed(reservation.reservationId(), LocationReservationStatus.RELEASED) != 1) {
            throw new IllegalStateException("Reservation state changed while locked");
        }
        return response(requireForUpdate(fulfillmentLocationId, reservationId), false);
    }

    /**
     * 환불·반품 검수 통과로 판매 확정(CLAIMED) 재고 일부를 판매 가능 수량으로 되돌린다.
     * 같은 restock key는 한 번만 적용되며, 다른 내용으로 재사용하면 거절한다. item별 누적 restock 수량은
     * reservation item 수량을 넘지 못한다. reservation row lock으로 같은 reservation의 동시 restock을 직렬화한다.
     */
    @Transactional
    public LocationResponse.Reservation restock(UUID fulfillmentLocationId, UUID reservationId, String restockKey,
                                                List<Item> requestedItems) {
        validateLocation(fulfillmentLocationId);
        validateIdempotencyKey(restockKey);
        List<LocationReservationItemRecord> requested = normalize(requestedItems);
        // 같은 restock key가 서로 다른 reservation id로 동시에 들어오면 각자 자기 reservation 행만 잠가
        // 둘 다 restock 행 부재를 보고 재고를 두 번 복원할 수 있다. key 단위 advisory lock으로 직렬화한다.
        repository.lockRestockKey(restockKey);
        LocationReservationRecord reservation = requireForUpdate(fulfillmentLocationId, reservationId);
        UUID existingReservation = repository.findRestockReservation(restockKey);
        if (existingReservation != null) {
            if (!existingReservation.equals(reservationId)
                    || !sameItems(repository.findRestock(restockKey), requested)) {
                throw new InventoryLocationException(InventoryLocationException.Code.IDEMPOTENCY_CONFLICT,
                        "Restock key was used for different facts");
            }
            return response(reservation, true);
        }
        if (reservation.status() != LocationReservationStatus.CLAIMED) throw invalidState("Only claimed stock can be restocked");
        Map<String, LocationReservationItemRecord> sold = new TreeMap<>();
        for (LocationReservationItemRecord item : reservation.items()) sold.put(item.sellerId() + ":" + item.skuId(), item);
        Instant now = clock.instant();
        for (LocationReservationItemRecord item : requested) {
            LocationReservationItemRecord soldItem = sold.get(item.sellerId() + ":" + item.skuId());
            if (soldItem == null) throw invalid("Restock item is not part of the reservation");
            int already = repository.restockedQuantity(reservationId, item.sellerId(), item.skuId());
            if (already + item.quantity() > soldItem.quantity()) {
                throw invalidState("Restock quantity exceeds the sold quantity");
            }
            if (repository.restoreClaimed(fulfillmentLocationId, item.sellerId(), item.skuId(), item.quantity()) != 1) {
                throw new IllegalStateException("Claimed stock is inconsistent with its reservation");
            }
            if (repository.insertRestock(restockKey, reservationId, item.sellerId(), item.skuId(),
                    item.quantity(), now) != 1) {
                throw new InventoryLocationException(InventoryLocationException.Code.IDEMPOTENCY_CONFLICT,
                        "Restock key was concurrently used");
            }
        }
        return response(reservation, false);
    }

    private static boolean sameItems(List<LocationReservationItemRecord> stored, List<LocationReservationItemRecord> requested) {
        Map<String, Integer> left = new TreeMap<>();
        for (LocationReservationItemRecord item : stored) left.put(item.sellerId() + ":" + item.skuId(), item.quantity());
        Map<String, Integer> right = new TreeMap<>();
        for (LocationReservationItemRecord item : requested) right.put(item.sellerId() + ":" + item.skuId(), item.quantity());
        return left.equals(right);
    }

    @Transactional
    public LocationResponse.Reservation release(UUID fulfillmentLocationId, UUID reservationId) {
        validateLocation(fulfillmentLocationId);
        LocationReservationRecord reservation = requireForUpdate(fulfillmentLocationId, reservationId);
        if (reservation.status() == LocationReservationStatus.RELEASED || reservation.status() == LocationReservationStatus.EXPIRED
                || reservation.status() == LocationReservationStatus.CANCELLED) {
            return response(reservation, true);
        }
        if (reservation.status() != LocationReservationStatus.RESERVED) {
            throw invalidState("Only reserved stock can be released");
        }
        for (LocationReservationItemRecord item : reservation.items()) {
            if (repository.releaseReserved(fulfillmentLocationId, item.sellerId(), item.skuId(), item.quantity()) != 1) {
                throw new IllegalStateException("Reserved stock is inconsistent with its reservation");
            }
        }
        transition(reservation.reservationId(), LocationReservationStatus.RELEASED);
        return response(requireForUpdate(fulfillmentLocationId, reservationId), false);
    }

    @Transactional
    public int expireDue(int limit) {
        if (limit < 1 || limit > 1000) throw invalid("Expiry batch size must be between 1 and 1000");
        List<LocationReservationRecord> due = repository.findDueForUpdate(
                ownedFulfillmentLocationId, clock.instant(), limit);
        for (LocationReservationRecord reservation : due) {
            for (LocationReservationItemRecord item : reservation.items()) {
                if (repository.releaseReserved(reservation.fulfillmentLocationId(), item.sellerId(), item.skuId(),
                        item.quantity()) != 1) {
                    throw new IllegalStateException("Reserved stock is inconsistent with an expired reservation");
                }
            }
            transition(reservation.reservationId(), LocationReservationStatus.EXPIRED);
        }
        return due.size();
    }

    private LocationReservationRecord requireForUpdate(UUID fulfillmentLocationId, UUID reservationId) {
        LocationReservationRecord reservation = repository.findForUpdate(fulfillmentLocationId, reservationId);
        if (reservation == null) throw notFound("Reservation not found");
        return reservation;
    }

    private void transition(UUID reservationId, LocationReservationStatus status) {
        if (repository.transitionReserved(reservationId, status) != 1) {
            throw new IllegalStateException("Reservation state changed while locked");
        }
    }

    private List<LocationReservationItemRecord> normalize(List<Item> requestedItems) {
 if (requestedItems == null || requestedItems.isEmpty()) throw invalid("At least one item is required");
 Map<String, LocationReservationItemRecord> sorted = new TreeMap<>();
 for (Item item : requestedItems) {
  if (item == null || item.sellerId() == null || item.quantity() < 1) throw invalid("Seller id and positive quantity are required");
  validateSku(item.skuId());
  String key = item.sellerId() + ":" + item.skuId();
  if (sorted.putIfAbsent(key, new LocationReservationItemRecord(item.sellerId(), item.skuId(), item.quantity())) != null) {
   throw invalid("Duplicate seller/SKU lines are not allowed");
  }
 }
 return List.copyOf(sorted.values());
 }

 private LocationResponse.Reservation response(LocationReservationRecord reservation, boolean replayed) {
        List<LocationResponse.Reservation.Item> items = reservation.items().stream()
                .map(item -> new LocationResponse.Reservation.Item(item.sellerId(), item.skuId(), item.quantity())).toList();
        return new LocationResponse.Reservation(reservation.reservationId(), reservation.fulfillmentLocationId(),
                reservation.orderId(), reservation.idempotencyKey(), reservation.status(), items,
                reservation.createdAt(), reservation.expiresAt(), replayed);
    }

    private LocationResponse.Stock stockResponse(LocationStockRecord stock) {
        return new LocationResponse.Stock(stock.fulfillmentLocationId(), stock.sellerId(), stock.skuId(), stock.initialCapacity(),
                stock.availableQuantity(), stock.reservedQuantity(), stock.claimedQuantity());
    }

    private void validateLocation(UUID fulfillmentLocationId) {
        if (fulfillmentLocationId == null || !ownedFulfillmentLocationId.equals(fulfillmentLocationId)) {
            throw notFound("Fulfillment location not found");
        }
    }

    private void validateSku(String skuId) {
        if (skuId == null || !SKU_IDENTIFIER.matcher(skuId).matches()) throw invalid("SKU id is invalid");
    }

    private void validateIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
            throw invalid("Idempotency-Key must contain between 1 and 128 characters");
        }
    }

    private InventoryLocationException invalid(String message) {
        return new InventoryLocationException(InventoryLocationException.Code.INVALID_REQUEST, message);
    }

    private InventoryLocationException invalidState(String message) {
        return new InventoryLocationException(InventoryLocationException.Code.INVALID_STATE, message);
    }

    private InventoryLocationException notFound(String message) {
        return new InventoryLocationException(InventoryLocationException.Code.NOT_FOUND, message);
    }
}

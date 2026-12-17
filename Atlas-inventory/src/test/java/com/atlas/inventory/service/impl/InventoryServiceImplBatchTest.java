package com.atlas.inventory.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.inventory.dto.request.InventoryRequest;
import com.atlas.inventory.exception.InventoryException;
import com.atlas.inventory.persistence.entity.InventoryPool;
import com.atlas.inventory.persistence.entity.InventoryPool.InventoryPoolId;
import com.atlas.inventory.persistence.entity.Reservation;
import com.atlas.inventory.dto.response.InventoryResponse;
import com.atlas.inventory.model.ReservationStatus;
import com.atlas.inventory.repository.InventoryPoolRepository;
import com.atlas.inventory.repository.InventoryReadRepository;
import com.atlas.inventory.repository.LocationRepository;
import com.atlas.inventory.repository.StockRepository;
import com.atlas.inventory.repository.ReservationRepository;
import java.util.ArrayList;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;
import org.springframework.data.domain.Limit;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

class InventoryServiceImplBatchTest {
    private final InventoryPoolRepository pools = mock(InventoryPoolRepository.class);
    private final ReservationRepository reservations = mock(ReservationRepository.class);
    private final StockRepository stock = mock(StockRepository.class);
    private final LocationRepository locations = mock(LocationRepository.class);
    private final InventoryReadRepository inventoryReads = mock(InventoryReadRepository.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final UUID orderId = UUID.randomUUID();
    private final UUID seller = UUID.randomUUID();
    private final UUID locationId = UUID.randomUUID();
    private final List<Reservation> stored = new ArrayList<>();
    private InventoryServiceImpl service;

    @BeforeEach
    void setUp() {
        when(transactions.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        when(locations.select(any(), any())).thenReturn(Optional.of(locationId));
        when(reservations.findLockedByOrderId(orderId)).thenAnswer(call -> new ArrayList<>(stored));
        when(reservations.save(any(Reservation.class))).thenAnswer(call -> {
            Reservation row = call.getArgument(0);
            stored.add(row);
            return row;
        });
        when(reservations.saveAll(ArgumentMatchers.<Iterable<Reservation>>any())).thenAnswer(call -> {
            Iterable<Reservation> rows = call.getArgument(0);
            List<Reservation> saved = new ArrayList<>();
            rows.forEach(saved::add);
            stored.clear();
            stored.addAll(saved);
            return saved;
        });
        service = new InventoryServiceImpl(pools, reservations, stock, locations, inventoryReads, transactions, Clock.systemUTC());
    }

    @Test
    void reservesSortedLinesAndClaimsOrReleasesAllRows() {
        when(stock.reserve(seller, "A", locationId, 2)).thenReturn(1);
        when(stock.reserve(seller, "B", locationId, 3)).thenReturn(1);
        when(stock.claim(seller, "A", locationId, 2)).thenReturn(1);
        when(stock.claim(seller, "B", locationId, 3)).thenReturn(1);
        when(stock.release(seller, "A", locationId, 2)).thenReturn(1);
        when(stock.release(seller, "B", locationId, 3)).thenReturn(1);
        var request = new InventoryRequest.ReserveInventoryBatch(orderId, null, List.of(
                new InventoryRequest.ReserveInventoryBatch.Item(seller, "B", 3),
                new InventoryRequest.ReserveInventoryBatch.Item(seller, "A", 2)));

        var result = service.reserveAll(request);
        assertEquals(List.of("A", "B"), result.stream().map(r -> r.skuId()).toList());
        assertEquals(List.of(locationId, locationId), result.stream().map(r -> r.locationId()).toList());
        InOrder ordered = inOrder(stock);
        ordered.verify(stock).reserve(seller, "A", locationId, 2);
        ordered.verify(stock).reserve(seller, "B", locationId, 3);
        assertEquals(2, service.claimAll(orderId).size());
        stored.forEach(row -> row.setStatus(ReservationStatus.RESERVED));
        assertEquals(2, service.releaseAll(orderId).size());
        verify(stock).claim(seller, "A", locationId, 2);
        verify(stock).release(seller, "B", locationId, 3);
    }

    @Test
    void insufficientLaterLineThrowsTypedErrorAndRollsBackTransaction() {
        when(stock.reserve(seller, "A", locationId, 2)).thenReturn(1);
        when(stock.reserve(seller, "B", locationId, 3)).thenReturn(0);
        var request = new InventoryRequest.ReserveInventoryBatch(orderId, null, List.of(
                new InventoryRequest.ReserveInventoryBatch.Item(seller, "A", 2),
                new InventoryRequest.ReserveInventoryBatch.Item(seller, "B", 3)));

        InventoryException exception = assertThrows(InventoryException.class, () -> service.reserveAll(request));
        assertEquals(InventoryException.Code.INSUFFICIENT_STOCK, exception.code());
        verify(transactions).rollback(any(TransactionStatus.class));
    }

    @Test
    void singleTryReserveReturnsEmptyOnZeroUpdatedRowsWithoutSavingReservation() {
        when(stock.reserve(seller, "SKU", locationId, 1)).thenReturn(0);
        var request = new InventoryRequest.ReserveInventory(orderId, UUID.randomUUID(), seller, "SKU", 1);

        assertFalse(service.tryReserve(request).isPresent());
        verify(reservations, never()).save(any(Reservation.class));
    }

    /** 같은 SKU의 여러 줄은 location 선택 전에 수량이 합쳐지고, int 범위를 넘는 합은 거절한다(합이 정확히 최대값이면 허용). */
    @Test
    void sumsDuplicateSkuQuantitiesBeforeChoosingALocationAndRefusesIntOverflow() {
        service.findFulfillmentLocation(seller, List.of(item("A", 2), item("A", 3), item("B", 1)));

        verify(locations).advisorySelect(seller, Map.of("A", 5, "B", 1));

        service.findFulfillmentLocation(seller, List.of(item("A", Integer.MAX_VALUE - 1), item("A", 1)));

        verify(locations).advisorySelect(seller, Map.of("A", Integer.MAX_VALUE));
        InventoryException overflow = assertThrows(InventoryException.class,
                () -> service.findFulfillmentLocation(seller, List.of(item("A", Integer.MAX_VALUE), item("A", 1))));
        assertEquals(InventoryException.Code.INVALID_REQUEST, overflow.code());
    }

    /** 수량 1은 예약할 수 있고 0 이하는 거절한다. SKU 식별자는 128자까지만 받는다. */
    @Test
    void reservationQuantityMustBeAtLeastOneAndSkuIdAtMost128Characters() {
        when(stock.reserve(seller, "A", locationId, 1)).thenReturn(1);

        assertEquals(1, service.reserveAll(new InventoryRequest.ReserveInventoryBatch(orderId, null, List.of(item("A", 1))))
                .size());
        for (int badQuantity : new int[] {0, -1}) {
            assertEquals(InventoryException.Code.INVALID_REQUEST, assertThrows(InventoryException.class,
                    () -> service.reserveAll(new InventoryRequest.ReserveInventoryBatch(UUID.randomUUID(), null,
                            List.of(item("A", badQuantity))))).code());
            assertEquals(InventoryException.Code.INVALID_REQUEST, assertThrows(InventoryException.class,
                    () -> service.findFulfillmentLocation(seller, List.of(item("A", badQuantity)))).code());
        }
        service.findFulfillmentLocation(seller, List.of(item("x".repeat(128), 1)));
        assertEquals(InventoryException.Code.INVALID_REQUEST, assertThrows(InventoryException.class,
                () -> service.findFulfillmentLocation(seller, List.of(item("x".repeat(129), 1)))).code());
        assertEquals(InventoryException.Code.INVALID_REQUEST, assertThrows(InventoryException.class,
                () -> service.findFulfillmentLocation(seller, List.of(new InventoryRequest.ReserveInventoryBatch.Item(
                        UUID.randomUUID(), "A", 1)))).code());
    }

    /**
     * 출고된(CLAIMED) 예약의 재고 복원은 합쳐서 출고 수량까지만 가능하다(재고 보존). 정확히 남은 수량까지는 되고
     * 하나 더는 CONFLICT이며, 거절된 복원은 재고를 움직이지 않는다.
     */
    @Test
    void restoringClaimedStockNeverExceedsTheClaimedQuantityAndRejectedRestoresMoveNoStock() {
        Reservation claimed = new Reservation(orderId, null, seller, "A", 3, ReservationStatus.CLAIMED, locationId);
        stored.add(claimed);
        when(stock.restoreClaimed(eq(seller), eq("A"), eq(locationId), anyInt())).thenReturn(1);

        service.restoreClaimed(orderId, seller, "A", 1);
        service.restoreClaimed(orderId, seller, "A", 2);

        assertEquals(3, claimed.getRestoredQuantity());
        InventoryException overRestore = assertThrows(InventoryException.class,
                () -> service.restoreClaimed(orderId, seller, "A", 1));
        assertEquals(InventoryException.Code.CONFLICT, overRestore.code());
        assertEquals(InventoryException.Code.INVALID_REQUEST,
                assertThrows(InventoryException.class, () -> service.restoreClaimed(orderId, seller, "A", 0)).code());
        verify(stock).restoreClaimed(seller, "A", locationId, 1);
        verify(stock).restoreClaimed(seller, "A", locationId, 2);
        verify(stock, never()).restoreClaimed(seller, "A", locationId, 0);

        claimed.setStatus(ReservationStatus.RESERVED);
        assertEquals(InventoryException.Code.CONFLICT,
                assertThrows(InventoryException.class, () -> service.restoreClaimed(orderId, seller, "A", 1)).code());
        assertEquals(InventoryException.Code.NOT_FOUND,
                assertThrows(InventoryException.class, () -> service.restoreClaimed(orderId, seller, "OTHER", 1)).code());
    }

    /** 재고 이동 요청의 경계: 수량 1과 키 256자는 통과(이 시점에서 pool이 없어 POOL_NOT_FOUND), 0과 257자·같은 위치는 거절. */
    @Test
    void transferRequestBoundariesAreEnforcedBeforeAnyStockMoves() {
        UUID source = UUID.randomUUID();
        UUID destination = UUID.randomUUID();

        assertEquals(InventoryException.Code.POOL_NOT_FOUND, assertThrows(InventoryException.class,
                () -> service.transfer(transfer(source, destination, 1, "k".repeat(256)))).code());
        for (InventoryRequest.TransferInventory invalid : List.of(
                transfer(source, destination, 0, "key"), transfer(source, destination, 1, "k".repeat(257)),
                transfer(source, source, 1, "key"), transfer(source, null, 1, "key"), transfer(source, destination, 1, " "))) {
            assertEquals(InventoryException.Code.INVALID_REQUEST,
                    assertThrows(InventoryException.class, () -> service.transfer(invalid)).code());
        }
        verify(locations, never()).transfer(any(), any(), any(), any(), anyInt(), any(), any());
    }

    /** 초기 재고는 0 이상이다(0은 재고 없는 pool, 음수는 거절). 거절된 요청은 pool을 만들지 않는다. */
    @Test
    void initialStockMustNotBeNegativeAndAZeroPoolIsCreated() {
        service.createInventoryPool(new InventoryRequest.CreateInventoryPool(seller, "A", 0));

        verify(stock).ensurePool(seller, "A", 0);
        assertEquals(InventoryException.Code.INVALID_REQUEST, assertThrows(InventoryException.class,
                () -> service.createInventoryPool(new InventoryRequest.CreateInventoryPool(seller, "A", -1))).code());
        verify(stock, never()).ensurePool(seller, "A", -1);
    }

    /** location 재고 페이지: 한도 1~500, 한 건 더 읽어 다음 페이지가 있을 때만 cursor(마지막 SKU)를 낸다. */
    @Test
    void locationInventoryPageSizeBoundsAndNextCursorOnlyWhenOneMoreRowExists() {
        InventoryPool first = new InventoryPool(new InventoryPoolId(seller, locationId, "A"), 5);
        InventoryPool second = new InventoryPool(new InventoryPoolId(seller, locationId, "B"), 5);
        when(pools.findByIdSellerIdAndIdLocationIdAndIdSkuIdGreaterThanOrderByIdSkuId(seller, locationId, "",
                Limit.of(2))).thenReturn(List.of(first, second));
        when(pools.findByIdSellerIdAndIdLocationIdAndIdSkuIdGreaterThanOrderByIdSkuId(seller, locationId, "",
                Limit.of(501))).thenReturn(List.of());

        InventoryResponse.LocationInventoryPage page = service.findLocationInventoryPage(seller, locationId, 1, null);

        assertEquals(List.of("A"), page.items().stream().map(InventoryResponse.LocationInventory::skuId).toList());
        assertEquals("A", page.nextCursor());
        assertEquals(5, page.items().getFirst().available());
        assertEquals(null, service.findLocationInventoryPage(seller, locationId, 500, null).nextCursor());
        for (int bad : new int[] {0, 501}) {
            assertEquals(InventoryException.Code.INVALID_REQUEST, assertThrows(InventoryException.class,
                    () -> service.findLocationInventoryPage(seller, locationId, bad, null)).code());
        }
        // 정확히 한도만큼만 있으면 다음 페이지는 없다.
        when(pools.findByIdSellerIdAndIdLocationIdAndIdSkuIdGreaterThanOrderByIdSkuId(seller, locationId, "A",
                Limit.of(2))).thenReturn(List.of(second));
        assertEquals(null, service.findLocationInventoryPage(seller, locationId, 1, "A").nextCursor());
    }

    private InventoryRequest.ReserveInventoryBatch.Item item(String skuId, int quantity) {
        return new InventoryRequest.ReserveInventoryBatch.Item(seller, skuId, quantity);
    }

    private InventoryRequest.TransferInventory transfer(UUID source, UUID destination, int quantity, String key) {
        return new InventoryRequest.TransferInventory(seller, "A", source, destination, quantity, key, "rebalance");
    }
}

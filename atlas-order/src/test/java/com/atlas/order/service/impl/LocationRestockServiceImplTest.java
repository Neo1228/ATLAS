package com.atlas.order.service.impl;

import com.atlas.order.service.LocationClient;
import com.atlas.order.service.LocationRestockService;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.atlas.order.exception.LocationClientException;
import com.atlas.order.exception.OrderException;
import com.atlas.order.model.LocationRestockState;
import com.atlas.order.persistence.projection.LocationRestock;
import com.atlas.order.model.LocationReservationWorkflowState;
import com.atlas.order.repository.LocationReservationRepository;
import com.atlas.order.persistence.projection.ReservationWorkflowItemRecord;
import com.atlas.order.persistence.projection.ReservationWorkflowLocationSnapshot;
import com.atlas.order.persistence.projection.ReservationWorkflowSnapshot;
import com.atlas.order.repository.LocationRestockRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class LocationRestockServiceImplTest {
    private static final Instant NOW = Instant.parse("2026-11-09T12:00:00Z");

    @Test
    void stagesReturnRestockAtTheShipmentLocationAndItsReservation() {
        LocationReservationRepository workflows = mock(LocationReservationRepository.class);
        LocationRestockRepository restocks = mock(LocationRestockRepository.class);
        LocationClient inventory = mock(LocationClient.class);
        UUID orderId = UUID.randomUUID();
        UUID workflowId = UUID.randomUUID();
        UUID refundId = UUID.randomUUID();
        UUID sellerId = UUID.randomUUID();
        UUID locationA = UUID.randomUUID();
        UUID locationB = UUID.randomUUID();
        UUID reservationA = UUID.randomUUID();
        UUID reservationB = UUID.randomUUID();
        ReservationWorkflowSnapshot workflow = workflow(orderId,
                location(locationA, reservationA, sellerId, "sku-a", 2),
                location(locationB, reservationB, sellerId, "sku-a", 1));
        when(workflows.findByWorkflowId(workflowId)).thenReturn(workflow);
        LocationRestockService service = service(workflows, restocks, inventory);

        service.stageAtLocations(refundId, orderId, workflowId, sellerId,
                Map.of(locationA, Map.of("sku-a", 1), locationB, Map.of("sku-a", 1)));

        verify(restocks).insert(LocationRestockServiceImpl.restockKey(refundId), locationA, refundId, orderId,
                workflowId, reservationA, List.of(new ReservationWorkflowItemRecord(sellerId, "sku-a", 1)), NOW);
        verify(restocks).insert(LocationRestockServiceImpl.restockKey(refundId), locationB, refundId, orderId,
                workflowId, reservationB, List.of(new ReservationWorkflowItemRecord(sellerId, "sku-a", 1)), NOW);
    }

    @Test
    void rejectsRestockQuantityAboveTheSourceLocationClaim() {
        LocationReservationRepository workflows = mock(LocationReservationRepository.class);
        LocationRestockRepository restocks = mock(LocationRestockRepository.class);
        LocationClient inventory = mock(LocationClient.class);
        UUID orderId = UUID.randomUUID();
        UUID workflowId = UUID.randomUUID();
        UUID refundId = UUID.randomUUID();
        UUID sellerId = UUID.randomUUID();
        UUID location = UUID.randomUUID();
        ReservationWorkflowSnapshot workflow = workflow(orderId, location(location, UUID.randomUUID(), sellerId, "sku-a", 1));
        when(workflows.findByWorkflowId(workflowId)).thenReturn(workflow);

        assertThatThrownBy(() -> service(workflows, restocks, inventory).stageAtLocations(refundId, orderId,
                workflowId, sellerId, Map.of(location, Map.of("sku-a", 2))))
                .isInstanceOf(OrderException.class);

        verifyNoInteractions(restocks);
    }

    /**
     * 재고 복원은 판매된 위치 순서대로 요청 수량을 채우고(2+1 위치에서 3개 환불 = 2,1), 이미 채운 위치는 건너뛴다.
     * 판매한 수량보다 많이 환불하면 CONFLICT다. 판매자가 다른 줄은 다른 판매자의 환불에 쓰지 않는다.
     */
    @Test
    void restocksSoldQuantitiesLocationByLocationAndRefusesToRestoreMoreThanWasSold() {
        LocationReservationRepository workflows = mock(LocationReservationRepository.class);
        LocationRestockRepository restocks = mock(LocationRestockRepository.class);
        UUID orderId = UUID.randomUUID();
        UUID workflowId = UUID.randomUUID();
        UUID refundId = UUID.randomUUID();
        UUID sellerId = UUID.randomUUID();
        UUID locationA = UUID.randomUUID();
        UUID locationB = UUID.randomUUID();
        UUID reservationA = UUID.randomUUID();
        UUID reservationB = UUID.randomUUID();
        ReservationWorkflowSnapshot workflow = workflow(orderId,
                location(locationA, reservationA, UUID.randomUUID(), "sku-a", 9),
                location(locationA, reservationA, sellerId, "sku-a", 2),
                location(locationB, reservationB, sellerId, "sku-a", 1));
        when(workflows.findByWorkflowId(workflowId)).thenReturn(workflow);
        LocationRestockService service = service(workflows, restocks, mock(LocationClient.class));

        service.stage(refundId, orderId, workflowId, sellerId, Map.of("sku-a", 3));

        verify(restocks).insert(LocationRestockServiceImpl.restockKey(refundId), locationA, refundId, orderId,
                workflowId, reservationA, List.of(new ReservationWorkflowItemRecord(sellerId, "sku-a", 2)), NOW);
        verify(restocks).insert(LocationRestockServiceImpl.restockKey(refundId), locationB, refundId, orderId,
                workflowId, reservationB, List.of(new ReservationWorkflowItemRecord(sellerId, "sku-a", 1)), NOW);

        // 첫 위치에서 요청이 다 채워지면 다음 위치는 건드리지 않는다.
        LocationRestockRepository partial = mock(LocationRestockRepository.class);
        service(workflows, partial, mock(LocationClient.class)).stage(refundId, orderId, workflowId, sellerId,
                Map.of("sku-a", 2));
        verify(partial).insert(LocationRestockServiceImpl.restockKey(refundId), locationA, refundId, orderId,
                workflowId, reservationA, List.of(new ReservationWorkflowItemRecord(sellerId, "sku-a", 2)), NOW);
        verify(partial, never()).insert(any(), eq(locationB), any(), any(), any(), any(), any(), any());

        assertThatThrownBy(() -> service(workflows, mock(LocationRestockRepository.class), mock(LocationClient.class))
                .stage(refundId, orderId, workflowId, sellerId, Map.of("sku-a", 4)))
                .isInstanceOf(OrderException.class);
    }

    /** 재시도 가능한 실패는 지수 backoff(1,2,4초, 상한 1분)로 다시 예약하고, 시도 횟수가 한도(4)에 닿으면 검토 대상으로 넘긴다. */
    @Test
    void retryableRestockFailuresBackOffExponentiallyAndStopAtTheAttemptLimit() {
        LocationRestockRepository restocks = mock(LocationRestockRepository.class);
        LocationClient inventory = mock(LocationClient.class);
        UUID locationId = UUID.randomUUID();
        UUID reservationId = UUID.randomUUID();
        doThrow(new LocationClientException(LocationClientException.Failure.RETRYABLE_UNKNOWN, "UNAVAILABLE", "down"))
                .when(inventory).restock(any(), any(), any(), any());
        LocationRestockService service = service(mock(LocationReservationRepository.class), restocks, inventory);
        for (int attempt : new int[] {1, 2, 3}) {
            when(restocks.claimDue(any(), any(), anyInt(), any())).thenReturn(List.of(
                    new LocationRestock("key", locationId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                            reservationId, attempt, List.of())));

            service.recoverDue(10);

            verify(restocks).finish("key", locationId, attempt, LocationRestockState.PENDING, "UNAVAILABLE",
                    NOW.plusSeconds(1L << (attempt - 1)), NOW);
        }
        when(restocks.claimDue(any(), any(), anyInt(), any())).thenReturn(List.of(
                new LocationRestock("key", locationId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                        reservationId, 4, List.of())));

        service.recoverDue(10);

        verify(restocks).finish("key", locationId, 4, LocationRestockState.NEEDS_REVIEW, "UNAVAILABLE", NOW, NOW);
    }

    /** 복구 정책은 최대 backoff가 기본 backoff 이상이어야 하고(같으면 허용), 복구 batch 크기는 1~1000이다. */
    @Test
    void recoveryPolicyAndBatchSizeBoundaries() {
        LocationReservationRepository workflows = mock(LocationReservationRepository.class);
        LocationRestockRepository restocks = mock(LocationRestockRepository.class);
        LocationClient inventory = mock(LocationClient.class);
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

        assertThatThrownBy(() -> new LocationRestockServiceImpl(workflows, restocks, inventory, clock,
                Duration.ofSeconds(30), Duration.ofSeconds(2), Duration.ofSeconds(1), 4))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LocationRestockServiceImpl(workflows, restocks, inventory, clock,
                Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(1), 0))
                .isInstanceOf(IllegalArgumentException.class);
        LocationRestockService equalBackoff = new LocationRestockServiceImpl(workflows, restocks, inventory, clock,
                Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofSeconds(1), 1);

        assertEquals(0, equalBackoff.recoverDue(1));
        assertEquals(0, equalBackoff.recoverDue(1_000));
        assertThatThrownBy(() -> equalBackoff.recoverDue(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> equalBackoff.recoverDue(1_001)).isInstanceOf(IllegalArgumentException.class);
    }

    private static LocationRestockService service(LocationReservationRepository workflows,
            LocationRestockRepository restocks, LocationClient inventory) {
        return new LocationRestockServiceImpl(workflows, restocks, inventory, Clock.fixed(NOW, ZoneOffset.UTC),
                Duration.ofSeconds(30), Duration.ofSeconds(1), Duration.ofMinutes(1), 4);
    }

    private static ReservationWorkflowSnapshot workflow(UUID orderId, ReservationWorkflowLocationSnapshot... locations) {
        ReservationWorkflowSnapshot workflow = mock(ReservationWorkflowSnapshot.class);
        when(workflow.orderId()).thenReturn(orderId);
        when(workflow.state()).thenReturn(LocationReservationWorkflowState.CLAIMED);
        when(workflow.locations()).thenReturn(List.of(locations));
        return workflow;
    }

    private static ReservationWorkflowLocationSnapshot location(UUID locationId, UUID reservationId, UUID sellerId, String skuId,
            int quantity) {
        ReservationWorkflowLocationSnapshot location = mock(ReservationWorkflowLocationSnapshot.class);
        when(location.fulfillmentLocationId()).thenReturn(locationId);
        when(location.reservationId()).thenReturn(reservationId);
        when(location.items()).thenReturn(List.of(new ReservationWorkflowItemRecord(sellerId, skuId, quantity)));
        return location;
    }
}

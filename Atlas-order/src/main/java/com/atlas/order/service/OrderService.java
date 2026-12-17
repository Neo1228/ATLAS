package com.atlas.order.service;

import com.atlas.order.dto.response.OrderViewResponse;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OrderService {
    /** 주어진 ticket 중 주문이 참조하는 ticket id. 읽기 전용이며 admission 정리가 삭제 대상에서 제외할 때 쓴다. */
    List<UUID> referencedTicketIds(Collection<UUID> ticketIds);

    int expireDueOrders();
    OrderViewResponse.Order startCheckout(UUID campaignId, UUID ticketId);
    OrderViewResponse.Order submitPayment(UUID orderId);
    OrderViewResponse.Order completePaymentApproval(UUID orderId, String providerOrderId);
    OrderViewResponse.Order reconcilePayment(UUID orderId, String idempotencyKey);
    OrderViewResponse.Order cancel(UUID orderId, String idempotencyKey);
    OrderViewResponse.Order cancelFromProvider(UUID orderId, String cancelToken);
    OrderViewResponse.Order find(UUID orderId);

    /**
     * 여러 주문의 응답을 한 transaction에서 조립한다. checkout 응답처럼 child order를
     * 한 번에 직렬화하는 읽기 전용 경로에서 주문별 transaction·조회 반복을 피한다.
     */
    List<OrderViewResponse.Order> findAll(List<UUID> orderIds);
    boolean isOwnedByBuyer(UUID orderId, String buyerRef);
    OrderViewResponse.HistoryPage findBuyerOrderHistory(String buyerRef, Integer limit, String cursor);

    /**
     * 판매자 주문 목록. 구매자 이력과 같은 keyset 페이지네이션을 쓴다.
     *
     * <p>이 API 가 없으면 판매자는 자기가 처리해야 할 orderId 를 알 수 없어, 배송·환불 등
     * 모든 이행 경로가 HTTP 만으로는 도달 불가능했다.
     */
    OrderViewResponse.HistoryPage findSellerOrderHistory(UUID sellerId, Integer limit, String cursor);
    /** 판매자만 자기 주문의 항목 식별자와 이행 필드를 조회한다. */
    OrderViewResponse.SellerOrderDetail findSellerOrder(UUID sellerId, UUID orderId);
    Optional<UUID> findDeliveredOrderItemId(String buyerRef, UUID productId);

    /** PAID 주문 항목 중 attribution token과 비딩 attribution을 조회한다. 광고 전환 reconciliation용이다. */
    List<OrderViewResponse.PaidAttribution> findPaidAttributions(Collection<String> attributionTokens);

    /** 특정 PAID 주문의 항목 attribution을 조회한다. 공개 주문 응답에 token을 노출하지 않고 전환을 검증할 때 쓴다. */
    List<OrderViewResponse.PaidAttribution> findPaidAttributionsForOrder(UUID orderId);

    /** 완료된 환불을 주문 항목별 금액으로 조회한다. 광고 전환 보정 대조용 읽기 계약이다. */
    List<OrderViewResponse.AttributionRefund> findAttributionRefunds(UUID orderId);

    /**
     * 완료된(POSTED) provider 분쟁·역전 차감을 주문 항목별 금액으로 배분해 조회한다.
     * 완료 환불과 앞선 provider 차감을 뺀 항목 잔액에 비례해 배분한다. 광고 전환 보정 대조용 읽기 계약이다.
     */
    List<OrderViewResponse.AttributionLoss> findAttributionLosses(UUID orderId);
}

package com.atlas.application.controller.order;

import com.atlas.application.dto.response.PaymentHttpResponse;
import com.atlas.application.dto.request.OrderHttpRequest;
import com.atlas.application.service.PaymentRecoveryStatusService;
import com.atlas.order.dto.response.OrderViewResponse;
import com.atlas.order.dto.response.RefundResponse;
import com.atlas.order.dto.response.ReturnResponse;
import com.atlas.order.dto.request.OrderRequest;
import com.atlas.order.dto.response.CartResponse;
import com.atlas.order.model.OrderReturnStatus;
import com.atlas.order.service.OrderRefundService;
import com.atlas.order.service.OrderReorderService;
import com.atlas.order.service.OrderReturnService;
import com.atlas.order.service.ReturnRecommendationService;
import com.atlas.order.service.OrderService;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RequiredArgsConstructor
@RestController
@RequestMapping("/api")
public class OrderController {

    private final OrderService orders;
    private final OrderReorderService reorders;
    private final OrderRefundService refunds;
    private final OrderReturnService returns;
    private final ReturnRecommendationService recommendations;
    private final PaymentRecoveryStatusService paymentRecoveryStatus;

    @PostMapping("/campaigns/{campaignId}/tickets/{ticketId}/checkout")
    public OrderViewResponse.Order startCheckout(@PathVariable UUID campaignId, @PathVariable UUID ticketId) {
        return orders.startCheckout(campaignId, ticketId);
    }

    @PostMapping("/orders/{orderId}/payment")
    public OrderViewResponse.Order submitPayment(@PathVariable UUID orderId) {
        return orders.submitPayment(orderId);
    }

    @GetMapping("/orders/{orderId}/payment/status")
    public PaymentHttpResponse.RecoveryStatus paymentStatus(@PathVariable UUID orderId) {
        return paymentRecoveryStatus.status(orderId);
    }

    @PostMapping("/orders/{orderId}/reconcile")
    public OrderViewResponse.Order reconcile(@PathVariable UUID orderId,
                                   @RequestHeader("Idempotency-Key") String idempotencyKey) {
        return orders.reconcilePayment(orderId, idempotencyKey);
    }

    @PostMapping("/orders/{orderId}/cancel")
    public OrderViewResponse.Order cancel(@PathVariable UUID orderId,
                                @RequestHeader("Idempotency-Key") String idempotencyKey) {
        return orders.cancel(orderId, idempotencyKey);
    }

    @GetMapping("/orders/{orderId}/payment/return")
    public OrderViewResponse.Order paymentReturn(@PathVariable UUID orderId,
            @RequestParam("token") String providerOrderId) {
        return orders.completePaymentApproval(orderId, providerOrderId);
    }

    @GetMapping("/orders/{orderId}/payment/cancel")
    public OrderViewResponse.Order paymentCancel(@PathVariable UUID orderId,
            @RequestParam("state") String cancelToken) {
        return orders.cancelFromProvider(orderId, cancelToken);
    }


    @PostMapping("/orders/{orderId}/reorder")
    public CartResponse reorder(@PathVariable UUID orderId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody OrderHttpRequest.Reorder request) {
        return reorders.reorder(new OrderRequest.Reorder(orderId, idempotencyKey,
                request.confirmExistingCartMerge()));
    }

    @PostMapping("/sellers/{sellerId}/orders/{orderId}/cancellations")
    public RefundResponse.Refund cancelAtLocations(@PathVariable UUID sellerId, @PathVariable UUID orderId,
                                      @RequestHeader("Idempotency-Key") String idempotencyKey,
                                      @Valid @RequestBody OrderHttpRequest.Cancellation request) {
        OrderRequest.Cancellation cancellation = new OrderRequest.Cancellation(sellerId, orderId, idempotencyKey,
                request.items().stream()
                        .map(item -> new OrderRequest.Cancellation.Item(item.orderItemId(), item.quantity(),
                                item.fulfillmentLocationId()))
                        .toList());
        return refunds.cancelAtLocations(cancellation);
    }

    @PostMapping("/sellers/{sellerId}/orders/{orderId}/refund-records")
    public RefundResponse.Refund refund(@PathVariable UUID sellerId, @PathVariable UUID orderId,
                                      @RequestHeader("Idempotency-Key") String idempotencyKey,
                                      @Valid @RequestBody OrderHttpRequest.Refund request) {
        OrderRequest.Refund refundRequest = new OrderRequest.Refund(sellerId, orderId, idempotencyKey,
                request.items().stream()
                        .map(item -> new OrderRequest.Refund.Item(item.orderItemId(), item.quantity()))
                        .toList());
        return refunds.refund(refundRequest);
    }

    @GetMapping("/sellers/{sellerId}/orders/{orderId}/refund-record")
    public RefundResponse.RefundSummary refundSummary(@PathVariable UUID sellerId, @PathVariable UUID orderId) {
        return refunds.find(sellerId, orderId);
    }

    @GetMapping("/buyers/{buyerRef}/orders")
    public OrderViewResponse.HistoryPage buyerOrderHistory(@PathVariable String buyerRef,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "cursor", required = false) String cursor) {
        return orders.findBuyerOrderHistory(buyerRef, limit, cursor);
    }

    /**
     * 판매자 주문 목록.
     *
     * <p>이 엔드포인트가 없으면 판매자는 자기가 이행해야 할 {@code orderId} 를 API 로 알 수 없다.
     * 배송·환불·반품 검수는 모두 {@code /sellers/{sellerId}/orders/{orderId}/...} 형태이므로,
     * 목록 없이는 첫 호출부터 도달 불가능했다. 구매자 이력과 같은 keyset 페이지네이션을 쓴다.
     */
    @GetMapping("/sellers/{sellerId}/orders")
    public OrderViewResponse.HistoryPage sellerOrderHistory(@PathVariable UUID sellerId,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "cursor", required = false) String cursor) {
        return orders.findSellerOrderHistory(sellerId, limit, cursor);
    }

    @GetMapping("/sellers/{sellerId}/orders/{orderId}")
    public OrderViewResponse.SellerOrderDetail sellerOrderDetail(@PathVariable UUID sellerId, @PathVariable UUID orderId) {
        return orders.findSellerOrder(sellerId, orderId);
    }

    @GetMapping("/orders/{orderId}")
    public OrderViewResponse.Order find(@PathVariable UUID orderId) {
        return orders.find(orderId);
    }
    @PostMapping("/buyers/{buyerRef}/orders/{orderId}/returns")
    public ReturnResponse.OrderReturn requestReturn(@PathVariable String buyerRef, @PathVariable UUID orderId,
            @RequestHeader("Idempotency-Key") String idempotencyKey, @Valid @RequestBody OrderHttpRequest.Return request) {
        OrderRequest.Return command = new OrderRequest.Return(buyerRef, orderId, idempotencyKey,
                request.items().stream().map(item -> new OrderRequest.Return.Item(
                        item.orderItemId(), item.quantity(), item.shipmentId())).toList(),
                request.reason(), request.note());
        return returns.request(command);
    }

    /**
     * 구매자가 한 주문의 반품 목록을 본다.
     *
     * <p>returnId 를 모르면 상태를 확인할 수 없던 문제를 해결한다. 반품 요청 응답에는 id 가
     * 있지만, 앱을 다시 열거나 기록을 잃으면 조회 수단이 없었다.
     */
    @GetMapping("/buyers/{buyerRef}/orders/{orderId}/returns")
    public List<ReturnResponse.OrderReturn> findReturns(@PathVariable String buyerRef, @PathVariable UUID orderId) {
        return returns.findForBuyer(buyerRef, orderId);
    }
    @GetMapping("/sellers/{sellerId}/returns")
    public ReturnResponse.SellerOrderReturnPage sellerReturns(@PathVariable UUID sellerId,
            @RequestParam(value = "status", required = false) OrderReturnStatus status,
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "cursor", required = false) String cursor) {
        return returns.findForSeller(sellerId, status, limit, cursor);
    }

    @GetMapping("/buyers/{buyerRef}/orders/{orderId}/returns/{returnId}")
    public ReturnResponse.OrderReturn findReturn(@PathVariable String buyerRef, @PathVariable UUID orderId, @PathVariable UUID returnId) {
        return returns.find(buyerRef, orderId, returnId);
    }

    @PutMapping("/sellers/{sellerId}/orders/{orderId}/returns/{returnId}/receipt")
    public ReturnResponse.OrderReturn receiveReturn(@PathVariable UUID sellerId, @PathVariable UUID orderId, @PathVariable UUID returnId) {
        return returns.receive(sellerId, orderId, returnId);
    }

    /**
     * 판매자 반품 권고(ADR-0110). 상태와 돈을 바꾸지 않는 계산이라 본문을 받는 POST지만 멱등이다. 권고를 따르려면
     * 줄별 {@code suggestedResult}로 아래 검수 호출을 해야 하고, 환불은 그 호출만 실행한다.
     */
    @PostMapping("/sellers/{sellerId}/orders/{orderId}/returns/{returnId}/recommendation")
    public ReturnResponse.Recommendation recommendReturn(@PathVariable UUID sellerId, @PathVariable UUID orderId,
            @PathVariable UUID returnId, @Valid @RequestBody OrderHttpRequest.ReturnRecommendation request) {
        return recommendations.recommend(sellerId, orderId, returnId, new OrderRequest.ReturnRecommendation(
                request.items().stream().map(item -> new OrderRequest.ReturnRecommendation.Item(
                        item.orderItemId(), item.condition())).toList()));
    }

    @PutMapping("/sellers/{sellerId}/orders/{orderId}/returns/{returnId}/inspection")
    public ReturnResponse.OrderReturn inspectReturn(@PathVariable UUID sellerId, @PathVariable UUID orderId, @PathVariable UUID returnId,
            @Valid @RequestBody OrderHttpRequest.ReturnInspection request) {
        return returns.inspect(sellerId, orderId, returnId, new OrderRequest.ReturnInspection(
                request.items().stream().map(item -> new OrderRequest.ReturnInspection.Item(item.orderItemId(), item.result())).toList()));
    }
}

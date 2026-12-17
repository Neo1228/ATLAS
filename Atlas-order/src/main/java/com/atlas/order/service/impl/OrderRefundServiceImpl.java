package com.atlas.order.service.impl;

import com.atlas.catalog.service.SellerAccountStanding;
import com.atlas.settlement.dto.request.SettlementPostingRequest;
import com.atlas.order.dto.response.RefundResponse;
import com.atlas.order.dto.request.OrderRequest;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.exception.OrderException;
import com.atlas.order.persistence.entity.OrderItem;
import com.atlas.order.persistence.entity.OrderReturn;
import com.atlas.order.persistence.entity.PurchaseOrder;
import com.atlas.order.model.FulfillmentStatus;
import com.atlas.order.model.OrderRefundPaymentStatus;
import com.atlas.order.model.OrderRefundStatus;
import com.atlas.order.model.OrderReturnInspectionResult;
import com.atlas.order.model.OrderReturnStatus;
import com.atlas.order.model.OrderState;
import com.atlas.order.repository.OrderFulfillmentRepository;
import com.atlas.order.repository.OrderItemRepository;
import com.atlas.order.repository.OrderRefundRepository;
import com.atlas.order.repository.OrderRepository;
import com.atlas.order.repository.LocationReservationRepository;
import com.atlas.order.persistence.projection.ReservationWorkflowSnapshot;
import com.atlas.order.persistence.projection.ReservationWorkflowSnapshot.Location;
import com.atlas.order.model.LocationReservationWorkflowState;
import com.atlas.order.repository.OrderReturnRepository;
import com.atlas.order.persistence.projection.RefundRecord;
import com.atlas.order.persistence.projection.RefundRecord.Item;
import com.atlas.order.persistence.projection.RefundRecord.ItemLocation;
import com.atlas.order.persistence.projection.RefundRecord.Summary;
import com.atlas.order.service.LocationRestockService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.order.service.RefundPaymentOutboxService;
import com.atlas.order.service.RefundPaymentProcessService;
import com.atlas.order.service.RefundPaymentPreparationService;
import com.atlas.payment.dto.response.PaymentDisputeHoldResponse;
import com.atlas.payment.dto.response.PaymentProviderAdjustmentResponse;
import com.atlas.payment.dto.response.PaymentRefundResponse;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.model.PaymentRefundState;
import com.atlas.payment.model.ProviderAdjustmentKind;
import com.atlas.payment.model.ProviderAdjustmentStatus;
import com.atlas.payment.service.PaymentService;
import com.atlas.settlement.service.SettlementService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;


@Service
public class OrderRefundServiceImpl implements OrderRefundService {
    /** payment_refund_operation.idempotency_key 의 최대 길이. */
    private static final int MAX_PAYMENT_KEY_LENGTH = 128;

    private final OrderRepository orders;
    private final OrderItemRepository items;
    private final OrderFulfillmentRepository fulfillments;
    private final OrderRefundRepository refunds;
    private final InventoryService inventory;
    private final SettlementService settlement;
    private final PaymentService payments;
    private final OrderReturnRepository returns;
    private final Clock clock;
    private final TransactionTemplate transactions;
    private final Optional<LocationRestockService> restockService;
    private final Optional<LocationReservationRepository> reservationWorkflows;
    private final SellerAccountStanding sellerStanding;
    private final ClaimRejectedRefund claimRefunds;
    private final ProviderAdjustment providerAdjustments;
    private RefundPaymentProcessService refundProcess;
    private RefundPaymentOutboxService refundOutbox;
    private boolean resultEventAsyncDelivery;
    private RefundPaymentPreparationService preparationService;


    public OrderRefundServiceImpl(PlatformTransactionManager transactionManager, OrderRepository orders,
                                  OrderItemRepository items, OrderFulfillmentRepository fulfillments,
                                  OrderRefundRepository refunds, OrderReturnRepository returns, InventoryService inventory,
                                  SettlementService settlement, PaymentService payments, Clock clock,
            Optional<LocationRestockService> restockService, SellerAccountStanding sellerStanding) {
        this(transactionManager, orders, items, fulfillments, refunds, returns, inventory, settlement, payments,
                clock, restockService, Optional.empty(), sellerStanding);
    }

    @Autowired
    public OrderRefundServiceImpl(PlatformTransactionManager transactionManager, OrderRepository orders,
                                  OrderItemRepository items, OrderFulfillmentRepository fulfillments,
                                  OrderRefundRepository refunds, OrderReturnRepository returns, InventoryService inventory,
                                  SettlementService settlement, PaymentService payments, Clock clock,
            Optional<LocationRestockService> restockService, Optional<LocationReservationRepository> reservationWorkflows,
            SellerAccountStanding sellerStanding) {
        this.sellerStanding = Objects.requireNonNull(sellerStanding);
        this.restockService = restockService;
        this.reservationWorkflows = reservationWorkflows;
        this.transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.orders = Objects.requireNonNull(orders);
        this.items = Objects.requireNonNull(items);
        this.fulfillments = Objects.requireNonNull(fulfillments);
        this.refunds = Objects.requireNonNull(refunds);
        this.returns = Objects.requireNonNull(returns);
        this.inventory = Objects.requireNonNull(inventory);
        this.settlement = Objects.requireNonNull(settlement);
        this.payments = Objects.requireNonNull(payments);
        this.clock = Objects.requireNonNull(clock);
        this.claimRefunds = new ClaimRejectedRefund(orders, items, refunds, payments, settlement, clock,
                transactions);
        this.providerAdjustments = new ProviderAdjustment(orders, refunds, payments, settlement, transactions);
    }

    @Autowired(required = false)
    void setRefundPaymentProcessService(RefundPaymentProcessService refundProcess) {
        this.refundProcess = refundProcess;
    }

    @Autowired(required = false)
    void setRefundPaymentOutboxService(RefundPaymentOutboxService refundOutbox) {
        this.refundOutbox = refundOutbox;
    }

    @Autowired(required = false)
    void setResultEventAsyncDelivery(
            @Value("${atlas.refund.result-event.async-delivery:false}") boolean resultEventAsyncDelivery) {
        this.resultEventAsyncDelivery = resultEventAsyncDelivery;
    }

    @Autowired(required = false)
    void setRefundPaymentPreparationService(RefundPaymentPreparationService preparationService) {
        this.preparationService = preparationService;
    }

    @Override
    public RefundResponse.Refund cancelAtLocations(OrderRequest.Cancellation request) {
        if (request == null) throw invalidRequest("Cancellation request is required");
        validateRequest(request.sellerId(), request.orderId(), request.idempotencyKey());
        List<OrderRequest.Cancellation.Item> lines = normalizeCancellation(request);
        Map<UUID, UUID> locations = new HashMap<>();
        List<OrderRequest.Refund.Item> refundItems = new ArrayList<>();
        for (OrderRequest.Cancellation.Item line : lines) {
            locations.put(line.orderItemId(), line.fulfillmentLocationId());
            refundItems.add(new OrderRequest.Refund.Item(line.orderItemId(), line.quantity()));
        }
        OrderRequest.Refund refundRequest = new OrderRequest.Refund(request.sellerId(), request.orderId(),
                request.idempotencyKey(), refundItems);
        return submitReserved(reserveRefund(refundRequest, null, locations));
    }

    @Override
    public RefundResponse.Refund refund(OrderRequest.Refund request) {
        return refund(request, null);
    }

    @Override
    public List<UUID> prepareClaimRejectedRefunds(UUID checkoutId) {
        return claimRefunds.prepareClaimRejectedRefunds(checkoutId);
    }

    @Override
    public List<UUID> retryClaimRejectedRefunds(UUID checkoutId, String actor) {
        return claimRefunds.retryClaimRejectedRefunds(checkoutId, actor);
    }

    @Override
    public List<OrderRefundPaymentStatus> claimRejectedRefundStatuses(UUID checkoutId) {
        return claimRefunds.claimRejectedRefundStatuses(checkoutId);
    }

    @Override
    public boolean hasClaimRejectedRefund(UUID checkoutId) {
        return claimRefunds.hasClaimRejectedRefund(checkoutId);
    }

    @Override
    public RefundResponse.Refund processInspectedReturnRefund(UUID returnId) {
        return refund(inspectedReturnRequest(returnId), returnId);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public RefundResponse.Refund prepareInspectedReturnRefund(UUID returnId) {
        OrderRequest.Refund request = inspectedReturnRequest(returnId);
        RefundRecord reserved = reserveRefund(request, returnId);
        OrderRefundPaymentStatus status = refunds.paymentStatus(reserved.refundId());
        return response(reserved, status, null);
    }

    private OrderRequest.Refund inspectedReturnRequest(UUID returnId) {
        if (returnId == null) throw invalidRequest("Return id required");
        OrderReturn row = returns.findWithItemsByReturnId(returnId)
                .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Return not found"));
        List<OrderRequest.Refund.Item> passed = row.items().stream()
                .filter(item -> item.inspectionResult() == OrderReturnInspectionResult.PASSED)
                .map(item -> new OrderRequest.Refund.Item(item.orderItemId(), item.quantity()))
                .sorted((left, right) -> left.orderItemId().compareTo(right.orderItemId())).toList();
        if (passed.isEmpty()) throw conflict("Return has no passed inspection lines");
        // 영구 실패한 이전 시도가 있으면 회차를 올려 새 송금 작업을 만든다.
        //
        // 파생 키 "return-" + returnId 는 한 번 FAILED 가 되면 재사용할 수 없다(payment 계층이
        // terminal FAILED 를 즉시 반환한다). "return-<id>-r<n>" 을 쓰면 새 operation 이 생겨
        // 실제로 다시 송금을 시도한다. 회차는 기존 키 개수에서 유도하므로 호출자가
        // key 를 고를 필요가 없다.
        String baseKey = "return-" + returnId;
        // 회차 구분자 "-r" 까지 포함해 세야 다른 반품 키와 섞이지 않는다. key 의 유일 범위가
        // 주문이므로 같은 주문 안에서만 센다. 이 수는 기본 키 뒤에 붙은 재시도 회차(-r1, -r2, ...)의 개수다.
        int retryAttempts = refunds.countByKeyPrefix(row.orderId(), baseKey + "-r");
        String latestKey = retryAttempts == 0 ? baseKey : baseKey + "-r" + retryAttempts;
        // 가장 최근 시도가 영구 실패(FAILED)일 때만 다음 회차를 만든다. 실패가 아닌 시도(진행 중, 결과 불명,
        // 응답 유실)는 같은 키를 다시 써서 같은 송금 작업을 이어 가야 이중 환불이 생기지 않는다.
        // 기본 키가 FAILED 인데 "-r" 개수가 0이라고 기본 키를 다시 쓰면 첫 재시도가 terminal FAILED 를
        // 곧바로 돌려받아 영원히 송금되지 않는다(EXP-093 G1 통합 시험이 찾은 결함).
        boolean latestFailed = refunds.findByIdempotencyKey(row.orderId(), latestKey)
                .map(record -> refunds.paymentStatus(record.refundId()) == OrderRefundPaymentStatus.FAILED)
                .orElse(false);
        String idempotencyKey = latestFailed ? baseKey + "-r" + (retryAttempts + 1) : latestKey;
        return new OrderRequest.Refund(row.sellerId(), row.orderId(), idempotencyKey, passed);
    }

    private RefundResponse.Refund refund(OrderRequest.Refund request, UUID returnId) {
        if (request == null) throw invalidRequest("Refund request is required");
        return submitReserved(reserveRefund(request, returnId));
    }

    @Override
    public RefundResponse.Refund refundForDisabledSeller(OrderRequest.OperatorRefund request) {
        if (request == null) throw invalidRequest("Refund request is required");
        validateRequest(request.sellerId(), request.orderId(), request.idempotencyKey());
        if (request.actor() == null || request.actor().isBlank() || request.actor().length() > 128) {
            throw invalidRequest("Operator identity is required");
        }
        // 운영자가 Seller 대신 환불하는 것은 Seller가 더 이행할 수 없을 때만이다. 활성 Seller의 주문은
        // Seller 환불 경로가 맡는다.
        if (!sellerStanding.isDisabled(request.sellerId())) {
            throw conflict("Operator refunds are limited to suspended or closed Sellers");
        }
        RefundRecord reserved = Objects.requireNonNull(transactions.execute(transaction -> {
            List<OrderRequest.Refund.Item> lines = operatorRefundLines(request);
            RefundRecord record = reserveRefund(new OrderRequest.Refund(request.sellerId(), request.orderId(),
                    request.idempotencyKey(), lines), null);
            refunds.recordOperatorRefundAudit(record.refundId(), record.orderId(), record.sellerId(),
                    record.recordedAmountWon(), request.actor().trim(), clock.instant());
            return record;
        }));
        return submitReserved(reserved);
    }

    /**
     * 같은 key 재시도는 처음 예약한 품목을 그대로 쓴다. 새 요청은 아직 환불되지 않은 수량 전부다.
     * 출고 전 주문만 받으므로(아래 {@code reserveRefund}가 확인) 반품이 잡아 둔 수량은 없다.
     */
    private List<OrderRequest.Refund.Item> operatorRefundLines(OrderRequest.OperatorRefund request) {
        var prior = refunds.findByIdempotencyKey(request.orderId(), request.idempotencyKey());
        if (prior.isPresent()) {
            return prior.get().items().stream()
                    .map(item -> new OrderRequest.Refund.Item(item.orderItemId(), item.quantity())).toList();
        }
        requireOrder(request.orderId());
        Map<UUID, Integer> alreadyRefunded = refunds.refundedQuantitiesByOrder(request.orderId());
        List<OrderRequest.Refund.Item> lines = items.findByOrderOrderIdOrderBySkuIdAsc(request.orderId()).stream()
                .map(item -> new OrderRequest.Refund.Item(item.orderItemId(),
                        item.quantity() - alreadyRefunded.getOrDefault(item.orderItemId(), 0)))
                .filter(line -> line.quantity() > 0)
                .toList();
        if (lines.isEmpty()) throw conflict("Order has no refundable quantity");
        return lines;
    }

    private RefundResponse.Refund submitReserved(RefundRecord reserved) {
        OrderRefundPaymentStatus currentStatus = refunds.paymentStatus(reserved.refundId());
        if (currentStatus == OrderRefundPaymentStatus.NOT_APPLICABLE) {
            return response(reserved, currentStatus, null);
        }

        PurchaseOrder order = requireOrder(reserved.orderId());
        // 예약 시점에 고정한 payment key 를 그대로 쓴다. 다시 유도하면 다른 규칙으로
        // 만든 행이 새 송금 작업을 만들 수 있다.
        String paymentKey = refunds.paymentIdempotencyKey(reserved.refundId());
        if (preparationService != null && preparationService.enabled()
                && refunds.paymentOperationId(reserved.refundId()).isEmpty()) {
            return response(reserved, currentStatus, null);
        }
        if (refundOutbox != null && refundOutbox.enabled()
                && currentStatus != OrderRefundPaymentStatus.COMPLETED
                && currentStatus != OrderRefundPaymentStatus.FAILED) {
            UUID paymentOperationId = refunds.paymentOperationId(reserved.refundId())
                    .orElseThrow(() -> conflict("Order refund has no prepared payment operation"));
            refundOutbox.enqueue(reserved.refundId(), paymentOperationId, order.orderId(), order.checkoutId(),
                    reserved.recordedAmountWon(), paymentKey, clock.instant());
            return response(reserved, currentStatus, null);
        }
        PaymentRefundResponse payment;
        try {
            payment = order.checkoutId() == null
                    ? payments.refundOrder(order.orderId(), paymentKey, reserved.recordedAmountWon())
                    : payments.refundCheckout(order.checkoutId(), paymentKey, reserved.recordedAmountWon());
        } catch (PaymentException exception) {
            // 일시적 장애를 영구 실패로 만들지 않는다.
            //
            // 반품 환불의 idempotency key 는 "return-" + returnId 로 파생된다. 구매자·판매자가
            // key 를 고를 수 없으므로, 여기서 FAILED 를 기록하면 payment 계층의 terminal 처리
            // (executeRefundOperation 이 COMPLETED/FAILED 를 즉시 반환) 때문에 같은 반품은
            // 다시 송금을 시도하지 않는다. 즉 provider 가 잠깐 꺼져 있었던 것만으로 구매자가
            // 받아야 할 돈이 영구히 막힌다.
            //
            // 재시도 가능한 코드는 상태를 바꾸지 않고 그대로 올려, 같은 반품 검수를 다시
            // 호출하면 새 송금 시도가 나가게 한다.
            if (!isRetryableProviderFailure(exception)) {
                boolean[] processManaged = {false};
                transactions.execute(status -> {
                    refunds.updatePaymentStatus(reserved.refundId(), OrderRefundPaymentStatus.FAILED);
                    UUID operationId = refunds.paymentOperationId(reserved.refundId()).orElse(null);
                    if (refundProcess != null && refundProcess.enabled() && operationId != null) {
                        refundProcess.schedule(reserved.refundId(), operationId,
                                OrderRefundPaymentStatus.FAILED, clock.instant());
                        processManaged[0] = true;
                    } else {
                        settlement.releaseRefundReservation(new SettlementPostingRequest.Refund(
                                reserved.orderId(), reserved.refundId(), reserved.sellerId(),
                                reserved.recordedAmountWon()));
                    }
                    return null;
                });
                if (processManaged[0]) {
                    refundProcess.process(reserved.refundId());
                }
            }
            throw exception;
        }
        if (payment == null || payment.refundOperationId() == null) {
            throw conflict("PayPal refund facts do not match the order refund request");
        }
        return finalizeRefund(payment.refundOperationId(), () -> reserved);
    }

    private RefundRecord reserveRefund(OrderRequest.Refund request, UUID returnId) {
        return reserveRefund(request, returnId, Map.of());
    }

    private RefundRecord reserveRefund(OrderRequest.Refund request, UUID returnId,
            Map<UUID, UUID> cancellationLocations) {
        if (request == null) throw invalidRequest("Refund request is required");
        UUID sellerId = request.sellerId();
        UUID orderId = request.orderId();
        String idempotencyKey = request.idempotencyKey();
        validateRequest(sellerId, orderId, idempotencyKey);
        List<OrderRequest.Refund.Item> requestItems = normalize(request);
        return Objects.requireNonNull(transactions.execute(transaction -> {
            // 모든 환불·반품 경로가 주문 행 → (주문, key) advisory lock 순서를 지킨다. 검수 첫 단계는
            // 이미 주문 행을 쥔 채 prepareInspectedReturnRefund를 부르므로 key를 먼저 잡으면 40P01 교착이 난다.
            PurchaseOrder order = lockOrder(orderId);
            if (returnId != null) {
                if (order.reservationWorkflowId() != null && restockService.isEmpty()) {
                    throw conflict("Remote inventory restock is unavailable for this order");
                }
                if (!order.sellerId().equals(sellerId) || order.state() != OrderState.PAID)
                    throw conflict("Seller does not own paid order");
                FulfillmentStatus returnFulfillment = fulfillments.findById(orderId)
                        .orElseThrow(() -> conflict("Paid order has no fulfillment state")).status();
                OrderReturn persisted = returns.findWithLockByOrderIdAndReturnId(orderId, returnId)
                        .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Return not found"));
                if (persisted.status() != OrderReturnStatus.RECEIVED || returnFulfillment != FulfillmentStatus.DELIVERED
                        || !persisted.sellerId().equals(sellerId))
                    throw conflict("Return must be received for this delivered seller order");
                List<OrderRequest.Refund.Item> passedFacts = persisted.items().stream()
                        .filter(item -> item.inspectionResult() == OrderReturnInspectionResult.PASSED)
                        .map(item -> new OrderRequest.Refund.Item(item.orderItemId(), item.quantity()))
                        .sorted((left, right) -> left.orderItemId().compareTo(right.orderItemId())).toList();
                if (!passedFacts.equals(requestItems))
                    throw conflict("Refund lines must exactly match persisted passed inspection lines");
            }
            refunds.lockIdempotencyKey(orderId, idempotencyKey);
            // key 의 유일 범위는 (주문, key) 다. 다른 주문·다른 판매자가 같은 key 를 써도 서로
            // 막지 않고, 같은 주문 안에서 같은 key 로 다른 사실을 보내면 아래에서 CONFLICT 다.
            var existing = refunds.findByIdempotencyKey(orderId, idempotencyKey);
            if (existing.isPresent()) {
                RefundRecord prior = existing.get();
                List<OrderRequest.Refund.Item> priorItems = prior.items().stream()
                        .map(item -> new OrderRequest.Refund.Item(item.orderItemId(), item.quantity()))
                        .sorted((left, right) -> left.orderItemId().compareTo(right.orderItemId()))
                        .toList();
                if (!prior.sellerId().equals(sellerId) || !prior.orderId().equals(orderId)
                        || !priorItems.equals(requestItems)
                        || !sameLocations(prior.refundId(), cancellationLocations)) {
                    throw conflict("Idempotency key was used for different refund facts");
                }
                return prior;
            }

            if (!order.sellerId().equals(sellerId)) {
                throw conflict("Seller does not own order");
            }
            if (order.reservationWorkflowId() != null && restockService.isEmpty()) {
                throw conflict("Remote inventory restock is unavailable for this order");
            }
            if (order.state() != OrderState.PAID) {
                throw conflict("Only paid orders can be refunded");
            }
            FulfillmentStatus fulfillmentStatus = fulfillments.findById(orderId)
                    .orElseThrow(() -> conflict("Paid order has no fulfillment state")).status();
            if (returnId == null) {
                if (fulfillmentStatus != FulfillmentStatus.UNFULFILLED
                        && fulfillmentStatus != FulfillmentStatus.IN_PROGRESS)
                    throw conflict("Refunds not allowed after shipment begins");
            } else {
                OrderReturn row = returns.findWithLockByOrderIdAndReturnId(orderId, returnId)
                        .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Return not found"));
                if (!row.sellerId().equals(sellerId) || row.status() != OrderReturnStatus.RECEIVED
                        || fulfillmentStatus != FulfillmentStatus.DELIVERED)
                    throw conflict("Return must be received for this delivered seller order");
                List<OrderRequest.Refund.Item> passed = row.items().stream()
                        .filter(item -> item.inspectionResult() == OrderReturnInspectionResult.PASSED)
                        .map(item -> new OrderRequest.Refund.Item(item.orderItemId(), item.quantity()))
                        .sorted((left, right) -> left.orderItemId().compareTo(right.orderItemId())).toList();
                if (!passed.equals(requestItems))
                    throw conflict("Refund lines must exactly match persisted passed inspection lines");
            }

            List<OrderItem> orderItems = items.findByOrderOrderIdOrderBySkuIdAsc(orderId);
            if (orderItems.isEmpty()) throw conflict("Paid order has no items");
            Map<UUID, OrderItem> orderItemsById = new HashMap<>();
            for (OrderItem item : orderItems) {
                if (!sellerId.equals(item.sellerId())) throw conflict("Order contains an item owned by another seller");
                orderItemsById.put(item.orderItemId(), item);
            }

            validateCancellationLocations(order, orderItemsById, requestItems, cancellationLocations, returnId);

            Map<UUID, Integer> alreadyRefunded = refunds.refundedQuantitiesByOrder(orderId);
            Map<UUID, Integer> claimedByOpenReturns = new HashMap<>();
            Map<UUID, Integer> requestedQuantities = new HashMap<>();
            long recordedAmountWon = 0;

            try {
                if (returnId == null) {
                    for (OrderReturn returnRecord : returns.findAllByOrderId(orderId)) {
                        boolean openReturn = returnRecord.status() == OrderReturnStatus.REQUESTED
                                || returnRecord.status() == OrderReturnStatus.RECEIVED;
                        for (var line : returnRecord.items()) {
                            if (openReturn || line.inspectionResult() == OrderReturnInspectionResult.FAILED) {
                                claimedByOpenReturns.merge(line.orderItemId(), line.quantity(), Math::addExact);
                            }
                        }
                    }
                }
                for (OrderRequest.Refund.Item line : requestItems) {
                    OrderItem item = orderItemsById.get(line.orderItemId());
                    if (item == null) throw invalidRequest("Refund item does not belong to order");
                    int previouslyRefunded = alreadyRefunded.getOrDefault(item.orderItemId(), 0);
                    int claimedQuantity = claimedByOpenReturns.getOrDefault(item.orderItemId(), 0);
                    int previouslyClaimed = Math.addExact(previouslyRefunded, claimedQuantity);
                    if (previouslyClaimed > item.quantity()
                            || line.quantity() > item.quantity() - previouslyClaimed) {
                        throw conflict("Refund quantity exceeds remaining unclaimed ordered quantity");
                    }
                    requestedQuantities.put(item.orderItemId(), line.quantity());
                    recordedAmountWon = Math.addExact(recordedAmountWon,
                            item.refundAmountWon(line.quantity(), previouslyRefunded));

                }
            } catch (ArithmeticException overflow) {
                throw invalidRequest("Refund amount or quantity is too large");
            }
            boolean fullyRefunded = orderItems.stream().allMatch(item ->
                    alreadyRefunded.getOrDefault(item.orderItemId(), 0)
                            + requestedQuantities.getOrDefault(item.orderItemId(), 0) == item.quantity());
            OrderRefundStatus resultStatus = fullyRefunded
                    ? OrderRefundStatus.FULLY_RECORDED : OrderRefundStatus.PARTIALLY_RECORDED;
            var createdAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
            String paymentKey = paymentIdempotencyKey(order, idempotencyKey);
            UUID refundId = refunds.insertRequest(orderId, sellerId, idempotencyKey, paymentKey,
                    recordedAmountWon, resultStatus, createdAt);
            for (OrderRequest.Refund.Item line : requestItems) {
                refunds.insertRequestItem(refundId, line.orderItemId(), line.quantity(),
                        cancellationLocations.get(line.orderItemId()));
            }
            if (refunds.paymentStatus(refundId) != OrderRefundPaymentStatus.NOT_APPLICABLE) {
                if (preparationService != null && preparationService.enabled()) {
                    refunds.insertPreparation(refundId, createdAt);
                } else {
                    PaymentRefundResponse payment = order.checkoutId() == null
                            ? payments.prepareRefundOrder(orderId, paymentKey, recordedAmountWon)
                            : payments.prepareRefundCheckout(
                                    order.checkoutId(), paymentKey, recordedAmountWon);
                    refunds.linkPaymentOperation(refundId, payment.refundOperationId());
                    refunds.updatePaymentStatus(refundId, refundStatus(payment.status()));
                    settlement.reserveRefund(new SettlementPostingRequest.Refund(
                            orderId, refundId, sellerId, recordedAmountWon));
                }
            }
            return refunds.findByRefundId(refundId)
                    .orElseThrow(() -> new IllegalStateException("Refund request was not persisted"));
        }));
    }

    @Override
    public RefundResponse.Refund reconcilePayPalRefund(UUID paymentOperationId) {
        if (paymentOperationId == null) throw invalidRequest("Payment refund operation id is required");
        return finalizeRefund(paymentOperationId, () -> refunds.findByPaymentOperationId(paymentOperationId)
                .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND,
                        "Order refund request not found")));
    }

    @Override
    public void reconcilePayPalRefundResult(UUID paymentOperationId) {
        if (resultEventAsyncDelivery) return;
        reconcilePayPalRefund(paymentOperationId);
    }

    @Override
    public void applyProviderAdjustment(UUID adjustmentId) {
        providerAdjustments.applyProviderAdjustment(adjustmentId);
    }

    @Override
    public PaymentProviderAdjustmentResponse creditBackProviderReversal(UUID reversalAdjustmentId,
            String providerTransactionId, String actor) {
        return providerAdjustments.creditBackProviderReversal(reversalAdjustmentId, providerTransactionId, actor);
    }

    @Override
    public long disputeHoldWon(UUID sellerId) {
        return providerAdjustments.disputeHoldWon(sellerId);
    }

    /**
     * PayPal 결과를 주문 환불 요청과 원장에 반영한다. 환불 작업 행 → 주문 환불 요청 행 → 주문 행 순서로 잠근다(ADR-0116
     * 2절). 웹훅은 환불 작업 행을 쥔 채 같은 트랜잭션에서 여기로 온다. 여기서 환불 요청 행을 먼저 잡으면, 그 행 갱신의 FK
     * 검사가 환불 작업 행을 {@code FOR KEY SHARE}로 기다리는 사이 웹훅이 환불 요청 행을 기다려 교착(40P01)이 된다(CI 재현).
     */
    private RefundResponse.Refund finalizeRefund(UUID paymentOperationId, Supplier<RefundRecord> reservedRequest) {
        record Finalized(UUID refundId, String providerRefundId, boolean processScheduled) { }
        Finalized finalized = Objects.requireNonNull(transactions.execute(transaction -> {
            PaymentRefundResponse payment = payments.findRefundOperation(paymentOperationId);
            RefundRecord reserved = reservedRequest.get();
            if (payment == null || payment.amountWon() != reserved.recordedAmountWon()
                    || !"KRW".equals(payment.currency())) {
                throw conflict("PayPal refund facts do not match the order refund request");
            }
            refunds.linkPaymentOperation(reserved.refundId(), paymentOperationId);
            boolean changed = refunds.updatePaymentStatus(reserved.refundId(), refundStatus(payment.status()));
            OrderRefundPaymentStatus currentStatus = refunds.paymentStatus(reserved.refundId());
            RefundRecord current = refunds.findByRefundId(reserved.refundId())
                    .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND,
                            "Order refund request not found"));
            boolean terminal = currentStatus == OrderRefundPaymentStatus.COMPLETED
                    || currentStatus == OrderRefundPaymentStatus.FAILED;
            boolean useProcess = terminal && refundProcess != null && refundProcess.enabled();
            if (useProcess) {
                refundProcess.schedule(current.refundId(), paymentOperationId, currentStatus, clock.instant());
            } else {
                if (changed && currentStatus == OrderRefundPaymentStatus.COMPLETED) {
                    new RefundLedger(orders, items, refunds, inventory, settlement, returns, clock, restockService)
                            .apply(current);
                } else if (currentStatus == OrderRefundPaymentStatus.FAILED) {
                    settlement.releaseRefundReservation(new SettlementPostingRequest.Refund(
                            current.orderId(), current.refundId(), current.sellerId(),
                            current.recordedAmountWon()));
                }
                if (terminal) payments.markRefundApplied(paymentOperationId);
            }
            return new Finalized(current.refundId(), payment.providerRefundId(), useProcess);
        }));
        if (finalized.processScheduled()) refundProcess.process(finalized.refundId());
        RefundRecord updated = refunds.findByRefundId(finalized.refundId())
                .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Order refund request not found"));
        RefundResponse.Refund applied = response(updated, refunds.paymentStatus(finalized.refundId()),
                finalized.providerRefundId());
        if (restockService.isPresent() && !TransactionSynchronizationManager.isActualTransactionActive()) {
            // 외부 transaction(웹훅·대조) 안에서 원격 restock을 호출하면 transaction이 commit되기 전에
            // location HTTP가 나가고 실패 시 외부 transaction까지 롤백된다. staged 재입고는 전용 worker가 맡는다.
            restockService.get().dispatch(applied.refundId());
        }
        return applied;
    }

    static OrderRefundPaymentStatus refundStatus(PaymentRefundState state) {
        return switch (state) {
            case COMPLETED -> OrderRefundPaymentStatus.COMPLETED;
            case PENDING -> OrderRefundPaymentStatus.PENDING;
            case UNKNOWN -> OrderRefundPaymentStatus.UNKNOWN;
            case FAILED -> OrderRefundPaymentStatus.FAILED;
        };
    }

    @Override
    public RefundResponse.RefundSummary find(UUID sellerId, UUID orderId) {
        if (sellerId == null || orderId == null) throw invalidRequest("sellerId and orderId are required");
        PurchaseOrder order = requireOrder(orderId);
        if (!order.sellerId().equals(sellerId)) throw conflict("Seller does not own order");
        return refunds.findSummary(orderId)
                .map(summary -> {
                    if (!summary.sellerId().equals(sellerId)) throw conflict("Refund summary seller does not match order");
                    return new RefundResponse.RefundSummary(orderId, summary.status(), summary.recordedAmountWon(),
                            summary.updatedAt());
                })
                .orElseGet(() -> new RefundResponse.RefundSummary(orderId, OrderRefundStatus.NONE, 0, null));
    }

    private PurchaseOrder requireOrder(UUID orderId) {
        return orders.findById(orderId).orElseThrow(() -> new OrderException(
                OrderException.Code.NOT_FOUND, "Order not found"));
    }

    private PurchaseOrder lockOrder(UUID orderId) {
        return orders.findWithLockByOrderId(orderId).orElseThrow(() -> new OrderException(
                OrderException.Code.NOT_FOUND, "Order not found"));
    }

    private void validateCancellationLocations(PurchaseOrder order, Map<UUID, OrderItem> orderItemsById,
            List<OrderRequest.Refund.Item> requestItems, Map<UUID, UUID> locations, UUID returnId) {
        if (locations.isEmpty()) return;
        if (returnId != null) throw invalidRequest("Return refunds cannot specify cancellation locations");
        if (locations.size() != requestItems.size()) {
            throw invalidRequest("Every cancellation item requires one fulfillment location");
        }
        Map<UUID, Map<UUID, Integer>> alreadyByLocation = refunds.reservedLocationQuantities(order.orderId());
        if (order.reservationWorkflowId() == null) {
            for (var line : requestItems) {
                UUID location = locations.get(line.orderItemId());
                if (location == null || !location.equals(order.fulfillmentLocationId())) {
                    throw conflict("Cancellation location does not match the order fulfillment location");
                }
            }
            return;
        }
        ReservationWorkflowSnapshot workflow = reservationWorkflows
                .map(repository -> repository.findByWorkflowId(order.reservationWorkflowId()))
                .orElse(null);
        if (workflow == null || !workflow.orderId().equals(order.orderId())
                || workflow.state() != LocationReservationWorkflowState.CLAIMED) {
            throw conflict("Order inventory is not claimed for location cancellation");
        }
        Map<UUID, Map<String, Integer>> allocated = new HashMap<>();
        for (Location location : workflow.locations()) {
            Map<String, Integer> bySku = allocated.computeIfAbsent(location.fulfillmentLocationId(),
                    ignored -> new HashMap<>());
            for (var item : location.items()) {
                if (item.sellerId().equals(order.sellerId())) {
                    bySku.merge(item.skuId(), item.quantity(), Math::addExact);
                }
            }
        }
        for (var line : requestItems) {
            OrderItem item = orderItemsById.get(line.orderItemId());
            UUID location = locations.get(line.orderItemId());
            if (item == null || location == null) throw invalidRequest("Cancellation item is invalid");
            int already = alreadyByLocation.getOrDefault(item.orderItemId(), Map.of())
                    .getOrDefault(location, 0);
            int available = allocated.getOrDefault(location, Map.of()).getOrDefault(item.skuId(), 0);
            if (line.quantity() + already > available) {
                throw conflict("Cancellation quantity exceeds the location allocation");
            }
        }
    }

    private boolean sameLocations(UUID refundId, Map<UUID, UUID> requested) {
        Map<UUID, UUID> stored = new HashMap<>();
        for (ItemLocation location : refunds.findLocationsByRefundId(refundId)) {
            stored.put(location.orderItemId(), location.fulfillmentLocationId());
        }
        return stored.equals(requested);
    }

    private static List<OrderRequest.Cancellation.Item> normalizeCancellation(OrderRequest.Cancellation request) {
        if (request.items() == null || request.items().isEmpty()) {
            throw invalidRequest("At least one cancellation item is required");
        }
        List<OrderRequest.Cancellation.Item> lines = new ArrayList<>(request.items().size());
        HashSet<UUID> itemIds = new HashSet<>();
        for (OrderRequest.Cancellation.Item item : request.items()) {
            if (item == null || item.orderItemId() == null || item.quantity() <= 0
                    || item.fulfillmentLocationId() == null) {
                throw invalidRequest("Cancellation item, quantity, and location are required");
            }
            if (!itemIds.add(item.orderItemId())) {
                throw invalidRequest("Duplicate cancellation item ids must be combined");
            }
            lines.add(item);
        }
        lines.sort((left, right) -> left.orderItemId().compareTo(right.orderItemId()));
        return List.copyOf(lines);
    }

    private static List<OrderRequest.Refund.Item> normalize(OrderRequest.Refund request) {
        if (request == null || request.items() == null || request.items().isEmpty()) {
            throw invalidRequest("At least one refund item is required");
        }
        List<OrderRequest.Refund.Item> lines = new ArrayList<>(request.items().size());
        HashSet<UUID> itemIds = new HashSet<>();
        for (OrderRequest.Refund.Item item : request.items()) {
            if (item == null || item.orderItemId() == null || item.quantity() <= 0) {
                throw invalidRequest("Refund item id and positive quantity are required");
            }
            if (!itemIds.add(item.orderItemId())) throw invalidRequest("Duplicate order item ids must be combined");
            lines.add(item);
        }
        lines.sort((left, right) -> left.orderItemId().compareTo(right.orderItemId()));
        return List.copyOf(lines);
    }

    private static void validateRequest(UUID sellerId, UUID orderId, String idempotencyKey) {
        if (sellerId == null || orderId == null || idempotencyKey == null || idempotencyKey.isBlank()
                || idempotencyKey.length() > 128) {
            throw invalidRequest("Seller, order, and an idempotency key of at most 128 characters are required");
        }
    }

    /**
     * payment 계층에 넘길 환불 key 를 정한다.
     *
     * <p>환불 key 의 유일 범위는 주문이다. 직접 결제 주문은 결제 attempt 가 그 주문 하나의 것이라
     * key 를 그대로 넘겨도 범위가 같다. checkout 주문은 여러 판매자 주문이 attempt 하나를
     * 공유하고 payment 는 (attempt, key) 로 송금 작업을 식별하므로, 주문 id 를 붙여야 다른
     * 판매자의 같은 key 와 합쳐지지 않는다. payment key 는 최대 128자라 넘치면 key 를 SHA-256
     * 으로 줄인다. 결과는 환불 요청 행에 저장해 재시도마다 같은 값을 쓴다.
     */
    private static String paymentIdempotencyKey(PurchaseOrder order, String idempotencyKey) {
        if (order.checkoutId() == null) return idempotencyKey;
        String scoped = "order:" + order.orderId() + ":" + idempotencyKey;
        if (scoped.length() <= MAX_PAYMENT_KEY_LENGTH) return scoped;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(idempotencyKey.getBytes(StandardCharsets.UTF_8));
            return "order:" + order.orderId() + ":sha256:" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the Java platform", impossible);
        }
    }

    private static RefundResponse.Refund response(RefundRecord refund, OrderRefundPaymentStatus paymentStatus,
                                                String providerRefundId) {
        return new RefundResponse.Refund(refund.refundId(), refund.orderId(), refund.recordedAmountWon(),
                refund.status(), paymentStatus, providerRefundId, refund.createdAt());
    }

    private static OrderException conflict(String message) {
        return new OrderException(OrderException.Code.CONFLICT, message);
    }

    private static OrderException invalidRequest(String message) {
        return new OrderException(OrderException.Code.INVALID_REQUEST, message);
    }

    /**
     * provider 가 일시적으로 응답하지 못한 경우인지 판단한다.
     *
     * <p>이 경우는 송금 실패가 아니라 "아직 결과를 모름"에 가깝다. 영구 실패로 기록하면
     * 파생 idempotency key 때문에 재시도가 불가능해진다.
     */
    private static boolean isRetryableProviderFailure(PaymentException exception) {
        return exception.code() == PaymentException.Code.PAYMENT_PROVIDER_DISABLED
                || exception.code() == PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE;
    }


private static final class ClaimRejectedRefund {
    private final OrderRepository orders;
    private final OrderItemRepository items;
    private final OrderRefundRepository refunds;
    private final PaymentService payments;
    private final SettlementService settlement;
    private final Clock clock;
    private final TransactionTemplate transactions;

    ClaimRejectedRefund(OrderRepository orders, OrderItemRepository items, OrderRefundRepository refunds,
            PaymentService payments, SettlementService settlement, Clock clock, TransactionTemplate transactions) {
        this.orders = orders;
        this.items = items;
        this.refunds = refunds;
        this.payments = payments;
        this.settlement = settlement;
        this.clock = clock;
        this.transactions = transactions;
    }

    public List<UUID> prepareClaimRejectedRefunds(UUID checkoutId) {
        if (checkoutId == null) throw Errors.invalidRequest("Checkout id is required");
        return Objects.requireNonNull(transactions.execute(status -> {
            List<PurchaseOrder> children = orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId);
            if (children.isEmpty()) throw Errors.conflict("Checkout has no seller orders");
            List<UUID> operations = new ArrayList<>();
            String key = "claim-rejected:" + checkoutId;
            for (PurchaseOrder order : children) {
                requireClaimCompensationOrder(order);
                List<OrderItem> orderItems = items.findByOrderOrderIdOrderBySkuIdAsc(order.orderId());
                long amount = claimRefundAmount(order, orderItems);
                ClaimRefund prepared = prepareClaimRefund(order, key,
                        "order:" + order.orderId() + ":claim-rejected:" + checkoutId, orderItems, amount);
                operations.add(prepared.operationId());
            }
            return operations;
        }));
    }

    public List<UUID> retryClaimRejectedRefunds(UUID checkoutId, String actor) {
        if (checkoutId == null || actor == null || actor.isBlank() || actor.length() > 128) {
            throw Errors.invalidRequest("Checkout and operator are required");
        }
        return Objects.requireNonNull(transactions.execute(status -> {
            List<PurchaseOrder> children = orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId);
            if (children.isEmpty()) throw Errors.conflict("Checkout has no seller orders");
            List<UUID> operations = new ArrayList<>();
            String base = "claim-rejected:" + checkoutId;
            String retryPrefix = base + "-r";
            Instant now = clock.instant();
            for (PurchaseOrder order : children) {
                requireClaimCompensationOrder(order);
                RefundRecord latest = refunds.findLatestByKeyPrefix(order.orderId(), base).orElse(null);
                if (latest == null || refunds.paymentStatus(latest.refundId()) != OrderRefundPaymentStatus.FAILED) {
                    continue;
                }
                int attempt = refunds.countByKeyPrefix(order.orderId(), retryPrefix) + 1;
                String key = retryPrefix + attempt;
                List<OrderItem> orderItems = items.findByOrderOrderIdOrderBySkuIdAsc(order.orderId());
                long amount = claimRefundAmount(order, orderItems);
                ClaimRefund prepared = prepareClaimRefund(order, key,
                        "order:" + order.orderId() + ":claim-rejected:" + checkoutId + "-r" + attempt,
                        orderItems, amount);
                refunds.recordOperatorRefundAudit(prepared.refundId(), order.orderId(), order.sellerId(), amount,
                        actor.trim(), now);
                operations.add(prepared.operationId());
            }
            return operations;
        }));
    }

    private void requireClaimCompensationOrder(PurchaseOrder order) {
        if (order.state() != OrderState.INVENTORY_CLAIM_PENDING || order.reservationWorkflowId() == null) {
            throw Errors.conflict("Checkout is not awaiting rejected-claim compensation");
        }
    }

    private static boolean claimRefundItemsMatch(List<Item> reservedItems, List<OrderItem> orderItems) {
        if (reservedItems.size() != orderItems.size()) {
            return false;
        }
        var quantities = new HashMap<UUID, Integer>();
        for (OrderItem item : orderItems) {
            quantities.merge(item.orderItemId(), item.quantity(), Integer::sum);
        }
        for (Item item : reservedItems) {
            Integer quantity = quantities.remove(item.orderItemId());
            if (quantity == null || quantity != item.quantity()) {
                return false;
            }
        }
        return quantities.isEmpty();
    }

    private long claimRefundAmount(PurchaseOrder order, List<OrderItem> orderItems) {
        if (orderItems.isEmpty()) throw Errors.conflict("Order has no immutable items");
        long amount = 0;
        for (OrderItem item : orderItems) {
            if (!order.sellerId().equals(item.sellerId())) throw Errors.conflict("Order item seller mismatch");
            amount = Math.addExact(amount, item.lineTotalWon());
        }
        return amount;
    }

    private ClaimRefund prepareClaimRefund(PurchaseOrder order, String key, String paymentKey,
                                           List<OrderItem> orderItems, long amount) {
        refunds.lockIdempotencyKey(order.orderId(), key);
        RefundRecord reserved = refunds.findByIdempotencyKey(order.orderId(), key).orElse(null);
        if (reserved == null) {
            UUID refundId = refunds.insertRequest(order.orderId(), order.sellerId(), key, paymentKey, amount,
                    OrderRefundStatus.FULLY_RECORDED, clock.instant().truncatedTo(ChronoUnit.MICROS));
            for (OrderItem item : orderItems) {
                refunds.insertRequestItem(refundId, item.orderItemId(), item.quantity());
            }
            reserved = refunds.findByRefundId(refundId)
                    .orElseThrow(() -> new IllegalStateException("Refund request was not persisted"));
        } else if (reserved.recordedAmountWon() != amount || !reserved.sellerId().equals(order.sellerId())
                || !claimRefundItemsMatch(reserved.items(), orderItems)) {
            throw Errors.conflict("Claim-rejected refund facts changed");
        }
        OrderRefundPaymentStatus paymentStatus = refunds.paymentStatus(reserved.refundId());
        if (paymentStatus == OrderRefundPaymentStatus.PENDING
                || paymentStatus == OrderRefundPaymentStatus.UNKNOWN) {
            settlement.reserveRefund(new SettlementPostingRequest.Refund(
                    order.orderId(), reserved.refundId(), order.sellerId(), amount));
        }
        UUID operationId = refunds.paymentOperationId(reserved.refundId()).orElse(null);
        if (operationId == null) {
            PaymentRefundResponse payment = payments.prepareRefundCheckout(checkoutIdOf(order), paymentKey, amount);
            refunds.linkPaymentOperation(reserved.refundId(), payment.refundOperationId());
            operationId = payment.refundOperationId();
        }
        return new ClaimRefund(reserved.refundId(), operationId, amount);
    }

    private UUID checkoutIdOf(PurchaseOrder order) {
        UUID checkoutId = order.checkoutId();
        if (checkoutId == null) throw Errors.conflict("Claim compensation requires a checkout order");
        return checkoutId;
    }

    private record ClaimRefund(UUID refundId, UUID operationId, long amount) { }

    public List<OrderRefundPaymentStatus> claimRejectedRefundStatuses(UUID checkoutId) {
        if (checkoutId == null) throw Errors.invalidRequest("Checkout id is required");
        String key = "claim-rejected:" + checkoutId;
        return orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId).stream()
                .map(order -> refunds.findLatestByKeyPrefix(order.orderId(), key)
                        .map(record -> refunds.paymentStatus(record.refundId()))
                        .orElse(OrderRefundPaymentStatus.PENDING))
                .toList();
    }

    public boolean hasClaimRejectedRefund(UUID checkoutId) {
        if (checkoutId == null) return false;
        String key = "claim-rejected:" + checkoutId;
        return orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId).stream()
                .anyMatch(order -> refunds.findLatestByKeyPrefix(order.orderId(), key).isPresent());
    }
}

private static final class ProviderAdjustment {
    private final OrderRepository orders;
    private final OrderRefundRepository refunds;
    private final PaymentService payments;
    private final SettlementService settlement;
    private final TransactionTemplate transactions;

    ProviderAdjustment(OrderRepository orders, OrderRefundRepository refunds, PaymentService payments,
            SettlementService settlement, TransactionTemplate transactions) {
        this.orders = orders;
        this.refunds = refunds;
        this.payments = payments;
        this.settlement = settlement;
        this.transactions = transactions;
    }

    public void applyProviderAdjustment(UUID adjustmentId) {
        if (adjustmentId == null) throw Errors.invalidRequest("Provider adjustment id is required");
        transactions.executeWithoutResult(transaction -> {
            PaymentProviderAdjustmentResponse adjustment = payments.findProviderAdjustment(adjustmentId);
            if (adjustment.status() != ProviderAdjustmentStatus.POSTING) return;
            List<PurchaseOrder> owners = adjustment.orderId() != null
                    ? orders.findById(adjustment.orderId()).map(List::of).orElse(List.of())
                    : orders.findAllByCheckoutIdOrderBySellerIdAsc(adjustment.checkoutId());
            if (owners.size() != 1) {
                // 여러 판매자가 한 capture 를 나눠 가졌으면 provider 금액을 누구에게서 뺄지 정할 근거가 사건에 없다.
                payments.markProviderAdjustmentForReview(adjustmentId,
                        owners.isEmpty() ? "OWNER_ORDER_MISSING" : "MULTI_SELLER_CAPTURE");
                return;
            }
            PurchaseOrder order = owners.getFirst();
            if (adjustment.kind() == ProviderAdjustmentKind.CREDIT_BACK) {
                // 되돌리는 역전의 환불 분개를 반대 방향으로 옮긴다. 그 분개의 원천 id 가 역전 adjustment id 다.
                settlement.recordCreditBack(new SettlementPostingRequest.CreditBack(order.orderId(), adjustmentId,
                        adjustment.creditedAdjustmentId(), order.sellerId(), adjustment.amountWon()));
                payments.markProviderAdjustmentPosted(adjustmentId);
                return;
            }
            // 우리 환불과 같은 분개를 쓴다: 예약이 미지급 송금을 취소하고, 기록이 보류금 먼저 차감한다(V7 균형).
            SettlementPostingRequest.Refund posting = new SettlementPostingRequest.Refund(
                    order.orderId(), adjustmentId, order.sellerId(), adjustment.amountWon());
            settlement.reserveRefund(posting);
            settlement.recordRefund(posting);
            payments.markProviderAdjustmentPosted(adjustmentId);
        });
    }

    public PaymentProviderAdjustmentResponse creditBackProviderReversal(UUID reversalAdjustmentId,
            String providerTransactionId, String actor) {
        return Objects.requireNonNull(transactions.execute(transaction -> {
            UUID creditBackId = payments.recordReversalCreditBack(reversalAdjustmentId, providerTransactionId, actor);
            applyProviderAdjustment(creditBackId);
            PaymentProviderAdjustmentResponse creditBack = payments.findProviderAdjustment(creditBackId);
            if (creditBack.status() != ProviderAdjustmentStatus.POSTED) {
                // 역전이 원장에 들어간 이상 주인 주문은 하나다. 여기 오면 원장과 adjustment 가 어긋난 것이라 되돌린다.
                throw Errors.conflict("Reversal credit-back could not be posted to the seller ledger");
            }
            return creditBack;
        }));
    }

    /**
     * 진행 중 분쟁을 한 번 읽고, 그 주인 주문 중 이 판매자 것인지는 한 문장으로 거른다(ADR-0116 측정: 분쟁마다 주문을
     * 따로 찾으면 송금 worker 한 시도의 문장 수가 진행 중 분쟁 수에 비례했다).
     */
    public long disputeHoldWon(UUID sellerId) {
        if (sellerId == null) throw Errors.invalidRequest("Seller is required");
        List<PaymentDisputeHoldResponse> holds = payments.heldDisputes();
        if (holds.isEmpty()) return 0;
        return refunds.heldWonOwnedBySeller(sellerId,
                holds.stream().map(PaymentDisputeHoldResponse::orderId).toArray(UUID[]::new),
                holds.stream().map(PaymentDisputeHoldResponse::checkoutId).toArray(UUID[]::new),
                holds.stream().mapToLong(PaymentDisputeHoldResponse::amountWon).toArray());
    }
}

/** 환불 완료의 재고 복원, 정산 기록, 환불 상태 갱신을 각각 독립 단계로 실행한다. */
static final class RefundLedger {
    private final OrderRepository orders;
    private final OrderItemRepository items;
    private final OrderRefundRepository refunds;
    private final InventoryService inventory;
    private final SettlementService settlement;
    private final OrderReturnRepository returns;
    private final Clock clock;
    private final Optional<LocationRestockService> restockService;

    RefundLedger(OrderRepository orders, OrderItemRepository items, OrderRefundRepository refunds,
            InventoryService inventory, SettlementService settlement, OrderReturnRepository returns, Clock clock,
            Optional<LocationRestockService> restockService) {
        this.orders = orders;
        this.items = items;
        this.refunds = refunds;
        this.inventory = inventory;
        this.settlement = settlement;
        this.returns = returns;
        this.clock = clock;
        this.restockService = restockService;
    }

    /** rollback flag false 경로: 기존처럼 한 transaction 안에서 전체 순서를 실행한다. */
    void apply(RefundRecord refund) {
        restoreInventory(refund, false);
        recordSettlement(refund);
        finalizeStatus(refund);
    }

    void restoreInventory(RefundRecord refund, boolean idempotent) {
        PurchaseOrder order = lockOrder(refund.orderId());
        Map<UUID, OrderItem> orderItemsById = new HashMap<>();
        for (OrderItem item : items.findByOrderOrderIdOrderBySkuIdAsc(refund.orderId())) {
            if (!refund.sellerId().equals(item.sellerId())) {
                throw conflict("Order contains an item owned by another seller");
            }
            orderItemsById.put(item.orderItemId(), item);
        }
        Map<String, Integer> quantitiesBySku = new TreeMap<>();
        for (var line : refund.items()) {
            OrderItem item = orderItemsById.get(line.orderItemId());
            if (item == null) throw conflict("Refund item does not belong to order");
            quantitiesBySku.merge(item.skuId(), line.quantity(), Math::addExact);
        }
        List<ItemLocation> cancellationLocations = refunds.findLocationsByRefundId(refund.refundId());
        if (order.state() != OrderState.PAID) return;
        if (!cancellationLocations.isEmpty() && restockService.isEmpty()
                && order.reservationWorkflowId() != null) {
            throw conflict("Remote inventory restock is unavailable for this order");
        }
        if (order.reservationWorkflowId() != null) {
            if (restockService.isEmpty()) throw conflict("Remote inventory restock is unavailable for this order");
            long returnItemCount = returns.countItemsByRefundId(refund.refundId());
            if (returnItemCount > 0) {
                List<OrderReturnRepository.ReturnRestockAllocation> sourceAllocations =
                        returns.findRestockAllocationsByRefundId(refund.refundId());
                if (sourceAllocations.size() > returnItemCount) {
                    throw conflict("Return shipment source count is inconsistent");
                }
                Map<UUID, Map<String, Integer>> quantitiesByLocation = new HashMap<>();
                Map<String, Integer> locatedBySku = new HashMap<>();
                sourceAllocations.forEach(source ->
                        locatedBySku.merge(source.getSkuId(), source.getQuantity(), Math::addExact));
                for (var source : sourceAllocations) {
                    quantitiesByLocation.computeIfAbsent(source.getFulfillmentLocationId(), ignored -> new HashMap<>())
                            .merge(source.getSkuId(), source.getQuantity(), Math::addExact);
                }
                Map<String, Integer> unlocated = new HashMap<>();
                quantitiesBySku.forEach((sku, quantity) -> {
                    int missing = quantity - locatedBySku.getOrDefault(sku, 0);
                    if (missing < 0) throw conflict("Return shipment restock quantity exceeds refund lines");
                    if (missing > 0) unlocated.put(sku, missing);
                });
                if (!unlocated.isEmpty()) quantitiesByLocation.put(null, unlocated);
                restockService.get().stageAtLocations(refund.refundId(), order.orderId(),
                        order.reservationWorkflowId(), refund.sellerId(), quantitiesByLocation);
            } else if (!cancellationLocations.isEmpty()) {
                Map<UUID, Map<String, Integer>> quantitiesByLocation = new LinkedHashMap<>();
                for (ItemLocation location : cancellationLocations) {
                    OrderItem item = orderItemsById.get(location.orderItemId());
                    if (item == null) throw conflict("Cancellation location item does not belong to order");
                    quantitiesByLocation.computeIfAbsent(location.fulfillmentLocationId(), ignored -> new LinkedHashMap<>())
                            .merge(item.skuId(), location.quantity(), Math::addExact);
                }
                restockService.get().stageAtLocations(refund.refundId(), order.orderId(),
                        order.reservationWorkflowId(), refund.sellerId(), quantitiesByLocation);
            } else {
                restockService.get().stage(refund.refundId(), order.orderId(), order.reservationWorkflowId(),
                        refund.sellerId(), quantitiesBySku);
            }
        } else {
            for (Map.Entry<String, Integer> quantity : quantitiesBySku.entrySet()) {
                if (idempotent) {
                    inventory.restoreClaimed(order.orderId(), refund.sellerId(), quantity.getKey(),
                            quantity.getValue(), "refund:" + refund.refundId() + ":restore:" + quantity.getKey());
                } else {
                    inventory.restoreClaimed(order.orderId(), refund.sellerId(), quantity.getKey(),
                            quantity.getValue());
                }
            }
        }
    }

    void recordSettlement(RefundRecord refund) {
        settlement.recordRefund(new SettlementPostingRequest.Refund(
                refund.orderId(), refund.refundId(), refund.sellerId(), refund.recordedAmountWon()));
    }

    void finalizeStatus(RefundRecord refund) {
        PurchaseOrder order = lockOrder(refund.orderId());
        Map<UUID, Integer> completed = refunds.completedRefundedQuantitiesByOrder(order.orderId());
        List<OrderItem> orderItems = items.findByOrderOrderIdOrderBySkuIdAsc(order.orderId());
        boolean fullyRefunded = orderItems.stream()
                .allMatch(item -> completed.getOrDefault(item.orderItemId(), 0) >= item.quantity());
        OrderRefundStatus status = fullyRefunded
                ? OrderRefundStatus.FULLY_RECORDED : OrderRefundStatus.PARTIALLY_RECORDED;
        refunds.updateRefundStatus(refund.refundId(), status);
        refunds.refreshSummary(order.orderId(), refund.sellerId(), status, clock.instant());
    }

    private PurchaseOrder lockOrder(UUID orderId) {
        return orders.findWithLockByOrderId(orderId).orElseThrow(() ->
                new OrderException(OrderException.Code.NOT_FOUND, "Order not found"));
    }

    private static OrderException conflict(String message) {
        return new OrderException(OrderException.Code.CONFLICT, message);
    }
}

private static final class Errors {
    private Errors() { }

    static OrderException conflict(String message) {
        return new OrderException(OrderException.Code.CONFLICT, message);
    }

    static OrderException invalidRequest(String message) {
        return new OrderException(OrderException.Code.INVALID_REQUEST, message);
    }
}
}

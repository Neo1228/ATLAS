package com.atlas.order.service.impl;

import com.atlas.catalog.service.SellerAccountStanding;
import com.atlas.catalog.service.SellerCouponService;
import com.atlas.inventory.dto.response.InventoryResponse;
import com.atlas.inventory.model.ReservationStatus;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.dto.response.OrderViewResponse;
import com.atlas.order.exception.OrderException;
import com.atlas.order.model.BuyerCheckoutState;
import com.atlas.order.model.LocationReservationState;
import com.atlas.order.model.LocationReservationWorkflowState;
import com.atlas.order.model.OrderState;
import com.atlas.order.model.PaymentProcessOutcome;
import com.atlas.order.persistence.entity.BuyerCheckout;
import com.atlas.order.persistence.entity.OrderItem;
import com.atlas.order.persistence.entity.PurchaseOrder;
import com.atlas.order.repository.BuyerCheckoutRepository;
import com.atlas.order.repository.CheckoutFinalizerLeaseRepository;
import com.atlas.order.repository.ExpirySweepLockRepository;
import com.atlas.order.repository.OrderItemRepository;
import com.atlas.order.repository.OrderRepository;
import com.atlas.order.service.CheckoutPaymentProcessService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.config.ExpirySweepPolicy;
import com.atlas.order.service.LocationReservationService;
import com.atlas.order.service.OrderFulfillmentService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.order.model.OrderRefundPaymentStatus;
import com.atlas.payment.dto.response.PaymentResponse;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.service.PaymentService;
import com.atlas.settlement.dto.request.SettlementPostingRequest;
import com.atlas.settlement.service.SettlementService;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class CheckoutPaymentServiceImpl implements CheckoutPaymentService {
    private static final Logger LOGGER = LoggerFactory.getLogger(CheckoutPaymentServiceImpl.class);
    private static final long COMPENSATION_LOG_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();

    private final BuyerCheckoutRepository checkouts;
    private final OrderRepository orders;
    private final OrderItemRepository items;
    private final InventoryService inventory;
    private final OrderFulfillmentService fulfillment;
    private final PaymentService payments;
    private final SettlementService settlement;
    private final SellerCouponService sellerCoupons;
    private final SellerAccountStanding sellerStanding;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final ExpirySweepPolicy expirySweep;
    private final ExpirySweepLockRepository expirySweepLock;
    private final Optional<LocationReservationService> locationReservations;
    private final CheckoutFinalizerLeaseRepository leases;
    private final OrderRefundService orderRefunds;
    private final AtomicLong nextCompensationLogNanos = new AtomicLong();
    private CheckoutPaymentProcessService checkoutProcess;



    public CheckoutPaymentServiceImpl(PlatformTransactionManager transactionManager,
            BuyerCheckoutRepository checkouts, OrderRepository orders, OrderItemRepository items,
            InventoryService inventory, OrderFulfillmentService fulfillment, PaymentService payments,
            SettlementService settlement, SellerCouponService sellerCoupons, SellerAccountStanding sellerStanding,
            Clock clock,
            @Value("${atlas.orders.expiry-sweep-batch-size:100}") int expirySweepBatchSize,
            @Value("${atlas.orders.expiry-sweep-time-budget:PT2S}") Duration expirySweepTimeBudget,
            ExpirySweepLockRepository expirySweepLock,
            Optional<LocationReservationService> locationReservations,
            CheckoutFinalizerLeaseRepository leases, OrderRefundService orderRefunds) {
        this.locationReservations = locationReservations;
        this.leases = Objects.requireNonNull(leases);
        this.orderRefunds = Objects.requireNonNull(orderRefunds);
        this.transactions = new TransactionTemplate(transactionManager);
        this.checkouts = Objects.requireNonNull(checkouts);
        this.orders = Objects.requireNonNull(orders);
        this.items = Objects.requireNonNull(items);
        this.inventory = Objects.requireNonNull(inventory);
        this.fulfillment = Objects.requireNonNull(fulfillment);
        this.payments = Objects.requireNonNull(payments);
        this.settlement = Objects.requireNonNull(settlement);
        this.sellerCoupons = Objects.requireNonNull(sellerCoupons);
        this.sellerStanding = Objects.requireNonNull(sellerStanding);
        this.clock = Objects.requireNonNull(clock);
        this.expirySweep = new ExpirySweepPolicy(expirySweepBatchSize, expirySweepTimeBudget);
        this.expirySweepLock = expirySweepLock;
    }

    @Autowired
    void setCheckoutPaymentProcessService(CheckoutPaymentProcessService checkoutProcess) {
        this.checkoutProcess = checkoutProcess;
    }

    @Override
    public CheckoutResponse submit(UUID checkoutId) {
        if (checkoutId == null) {
            throw new OrderException(OrderException.Code.INVALID_REQUEST, "checkoutId required");
        }
        // 원격 재고 checkout은 승인까지만 진행한 뒤 claim을 확인하고 매입한다. 매입 뒤 재고 부족이 드러나면
        // 실제 청구 후 환불이 필요해지므로, 자금 이동 전에 재고를 판매 확정 상태로 만든다.
        boolean remote = checkoutHasRemoteReservation(checkoutId);
        BuyerCheckout currentCheckout = transactions.execute(status -> checkouts.findById(checkoutId)
                .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Checkout not found")));
        PaymentResponse preparedAttempt = null;
        if (currentCheckout.state() == BuyerCheckoutState.RESERVED
                || currentCheckout.state() == BuyerCheckoutState.PAYMENT_PENDING
                || currentCheckout.state() == BuyerCheckoutState.PAYMENT_UNKNOWN) {
            // payment attempt 준비는 payment 소유 transaction으로 분리한다.
            preparedAttempt = payments.prepareCheckout(checkoutId, BigDecimal.valueOf(currentCheckout.totalWon()));
        }
        PaymentResponse attempt = preparedAttempt;
        BuyerCheckout prepared = transactions.execute(status -> {
            BuyerCheckout checkout = checkouts.findWithLockByCheckoutId(checkoutId)
                    .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Checkout not found"));
            if (checkout.state() == BuyerCheckoutState.RESERVED) {
                List<PurchaseOrder> children = orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId);
                if (children.isEmpty()) {
                    throw new OrderException(OrderException.Code.CONFLICT, "Checkout has no Seller orders");
                }
                // checkout을 만든 뒤 Seller가 정지·폐쇄됐으면 결제로 넘어가지 않는다. 상태를 바꾸지 않고 거절하므로
                // 예약은 checkout 만료 sweep이 풀어 준다.
                if (children.stream().map(PurchaseOrder::sellerId).distinct().anyMatch(sellerStanding::isDisabled)) {
                    throw new OrderException(OrderException.Code.CONFLICT, "Seller is not accepting orders");
                }
                Instant now = clock.instant();
                if (children.stream().anyMatch(order -> order.state() != OrderState.RESERVED)) {
                    throw new OrderException(OrderException.Code.CONFLICT, "Checkout children are not all reserved");
                }
                if (children.stream().anyMatch(order -> order.checkoutExpiresAt() == null
                        || !now.isBefore(order.checkoutExpiresAt()))) {
                    checkout.markExpiryCancellation();
                    for (PurchaseOrder order : children) {
                        order.updateState(OrderState.CANCEL_PENDING, order.paymentAttemptId(), now);
                    }
                    checkout.update(BuyerCheckoutState.CANCEL_PENDING, checkout.totalWon(), now);
                    return checkout;
                }
                for (PurchaseOrder order : children) {
                    order.updateState(OrderState.PAYMENT_SUBMITTED, order.paymentAttemptId(), now);
                }
                checkout.update(BuyerCheckoutState.PAYMENT_PENDING, checkout.totalWon(), now);
            } else if (checkout.state() != BuyerCheckoutState.PAYMENT_PENDING
                    && checkout.state() != BuyerCheckoutState.PAYMENT_UNKNOWN) {
                throw new OrderException(OrderException.Code.CONFLICT,
                        "Checkout is not eligible for payment submission");
            }
            if (checkout.state() == BuyerCheckoutState.PAYMENT_PENDING
                    || checkout.state() == BuyerCheckoutState.PAYMENT_UNKNOWN) {
                if (attempt == null) {
                    throw new OrderException(OrderException.Code.CONFLICT, "Checkout payment attempt was not prepared");
                }
                for (PurchaseOrder order : orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId)) {
                    if (order.state() == OrderState.PAYMENT_SUBMITTED) {
                        order.updateState(OrderState.PAYMENT_SUBMITTED, attempt.attemptId(), clock.instant());
                    }
                }
            }
            return checkout;
        });
        if (attempt != null && prepared != null
                && prepared.state() != BuyerCheckoutState.PAYMENT_PENDING
                && prepared.state() != BuyerCheckoutState.PAYMENT_UNKNOWN) {
            payments.abandonUnstartedCheckout(checkoutId);
        }
        if (prepared != null && prepared.state() == BuyerCheckoutState.CANCEL_PENDING) {
            completeCancellationProcess(prepared);
        }
        if (prepared == null || (prepared.state() != BuyerCheckoutState.PAYMENT_PENDING
                && prepared.state() != BuyerCheckoutState.PAYMENT_UNKNOWN)) {
            throw new OrderException(OrderException.Code.CONFLICT, "Checkout is expired or terminal");
        }
        PaymentResponse payment;
        try {
            payment = remote
                    ? payments.submitCheckoutAuthorization(checkoutId, BigDecimal.valueOf(prepared.totalWon()))
                    : payments.submitCheckout(checkoutId, BigDecimal.valueOf(prepared.totalWon()));
        } catch (PaymentException exception) {
            if (exception.code() == PaymentException.Code.PAYMENT_PROVIDER_DISABLED) {
                PaymentResponse existingAttempt = payments.findCheckout(checkoutId);
                if (existingAttempt == null || existingAttempt.state() == PaymentState.NOT_STARTED) {
                    transactions.execute(status -> {
                        BuyerCheckout current = checkouts.findWithLockByCheckoutId(checkoutId)
                                .orElseThrow(() -> new OrderException(
                                        OrderException.Code.NOT_FOUND, "Checkout not found"));
                        if (current.state() == BuyerCheckoutState.PAYMENT_PENDING
                                || current.state() == BuyerCheckoutState.PAYMENT_UNKNOWN) {
                            Instant now = clock.instant();
                            for (PurchaseOrder order : orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId)) {
                                if (order.state() == OrderState.PAYMENT_SUBMITTED) {
                                    order.updateState(OrderState.RESERVED, order.paymentAttemptId(), now);
                                }
                            }
                            current.update(BuyerCheckoutState.RESERVED, current.totalWon(), now);
                        }
                        return null;
                    });
                }
            }
            throw exception;
        }
        BuyerCheckout latest = transactions.execute(status -> checkouts.findById(checkoutId)
                .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Checkout not found")));
        boolean cancellationRequested = (latest.state() == BuyerCheckoutState.CANCEL_PENDING || latest.state() == BuyerCheckoutState.CANCELLED);
        if ((cancellationRequested && payment.state() == PaymentState.AUTHORIZED)
                || (payment.state() == PaymentState.DECLINED && payment.authorizationActive())) {
            payment = payments.voidCheckoutAuthorization(checkoutId, "submit-void:" + checkoutId);
        }
        if (remote) payment = claimBeforeCapture(checkoutId, payment, "submit:" + checkoutId, cancellationRequested);
        return applyPaymentResult(checkoutId, payment, null);
    }

    @Override
    public CheckoutResponse completeApproval(UUID checkoutId, String providerOrderId) {
        PaymentResponse payment = payments.completeCheckoutApproval(checkoutId, providerOrderId);
        if (payment.state() == PaymentState.AUTHORIZATION_PENDING
                || payment.state() == PaymentState.CAPTURE_PENDING
                || payment.state() == PaymentState.UNKNOWN
                || payment.state() == PaymentState.VOID_PENDING) {
            return applyPaymentResult(checkoutId, payment, null);
        }
        return reconcile(checkoutId, "paypal-approval:" + providerOrderId);
    }

    @Override
    public CheckoutResponse reconcile(UUID checkoutId, String idempotencyKey) {
        return reconcile(checkoutId, idempotencyKey, null);
    }

    @Override
    public CheckoutResponse reconcileOwned(UUID checkoutId, String idempotencyKey, UUID leaseOwner) {
        if (leaseOwner == null) throw new OrderException(OrderException.Code.INVALID_REQUEST, "leaseOwner required");
        return reconcile(checkoutId, idempotencyKey, leaseOwner);
    }

    private CheckoutResponse reconcile(UUID checkoutId, String idempotencyKey, UUID leaseOwner) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 221) {
            throw new OrderException(OrderException.Code.INVALID_REQUEST, "Idempotency-Key is required");
        }
        boolean remote = checkoutHasRemoteReservation(checkoutId);
        BuyerCheckout current = transactions.execute(status -> checkouts.findById(checkoutId)
                .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Checkout not found")));
        boolean cancellationRequested = current.state() == BuyerCheckoutState.CANCEL_PENDING
                || current.state() == BuyerCheckoutState.CANCELLED;
        if (cancellationRequested && noProviderWork(payments.findCheckout(checkoutId))
                && payments.abandonUnstartedCheckout(checkoutId)) {
            // 취소가 요청됐고 아직 PSP 에 보낸 작업이 없다. 여기서 결제 계층의 reconcile 을 부르면
            // NOT_STARTED 승인 단계가 실행 가능하다고 판단되어(canExecutePhase) 구매자가 이미 취소한
            // checkout 에 새 PayPal 주문이 만들어진다. 시도를 먼저 종결(펜스)했으므로 provider 호출은
            // 더 일어나지 않고, 그때에만 예약을 풀어 닫는다. 펜스에 실패하면(이미 provider 단계)
            // 아래 일반 경로가 provider 결과로 수렴시킨다.
            return toResponse(closeCancellationWithoutProviderWork(checkoutId, leaseOwner));
        }
        if (cancellationRequested) {
            PaymentResponse currentPayment = payments.findCheckout(checkoutId);
            if (currentPayment != null && !noProviderWork(currentPayment)) {
                return completeCheckoutProcess(checkoutId, currentPayment);
            }
        }
        PaymentResponse payment = cancellationRequested
                ? payments.reconcileCheckoutForCancellation(checkoutId, idempotencyKey)
                : remote
                        ? payments.reconcileCheckoutAuthorization(checkoutId, idempotencyKey)
                        : payments.reconcileCheckout(checkoutId, idempotencyKey);
        if ((cancellationRequested && payment.state() == PaymentState.AUTHORIZED)
                || (payment.state() == PaymentState.DECLINED && payment.authorizationActive())) {
            payment = payments.voidCheckoutAuthorization(checkoutId, idempotencyKey + ":void");
        }
        if (remote) payment = claimBeforeCapture(checkoutId, payment, idempotencyKey, cancellationRequested);
        return applyPaymentResult(checkoutId, payment, leaseOwner);
    }

    /**
     * 승인된 원격 재고 checkout을 claim → 매입 순서로 진행한다. 모든 workflow가 claim돼야 매입하고,
     * claim이 만료·취소로 확정 거절되면 매입 대신 승인을 void해 자금 이동 없이 실패로 끝낸다. claim 결과가
     * 불확실하면 승인 상태를 유지하고 payment recovery가 같은 reservation ID로 다시 claim한다.
     */
    private PaymentResponse claimBeforeCapture(UUID checkoutId, PaymentResponse payment, String idempotencyKey,
                                               boolean cancellationRequested) {
        if (cancellationRequested) return payment;
        if (payment.state() == PaymentState.CAPTURED) {
            // 매입이 먼저 확정된 경우(이전 버전의 흐름 등)도 claim을 보장해야 PAID로 확정할 수 있다.
            claimRemoteInventory(checkoutId);
            return payment;
        }
        if (payment.state() != PaymentState.AUTHORIZED) return payment;
        return switch (claimRemoteInventory(checkoutId)) {
            case CLAIMED -> payments.reconcileCheckout(checkoutId, idempotencyKey + ":capture");
            case REJECTED -> payments.voidCheckoutAuthorization(checkoutId, idempotencyKey + ":claim-rejected-void");
            case PENDING -> payment;
        };
    }

    private LocationReservationService.ClaimOutcome claimRemoteInventory(UUID checkoutId) {
        LocationReservationService coordinator = locationReservations.orElse(null);
        if (coordinator == null) return LocationReservationService.ClaimOutcome.PENDING;
        List<PurchaseOrder> children = transactions.execute(status ->
                orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId));
        boolean pending = false;
        for (PurchaseOrder order : children) {
            if (order.reservationWorkflowId() == null) continue;
            LocationReservationService.ClaimOutcome outcome = coordinator.claim(order.reservationWorkflowId());
            if (outcome == LocationReservationService.ClaimOutcome.REJECTED) return outcome;
            if (outcome == LocationReservationService.ClaimOutcome.PENDING) pending = true;
        }
        return pending ? LocationReservationService.ClaimOutcome.PENDING
                : LocationReservationService.ClaimOutcome.CLAIMED;
    }

    private boolean remoteInventoryClaimed(List<PurchaseOrder> children) {
        LocationReservationService coordinator = locationReservations.orElse(null);
        if (coordinator == null) return false;
        for (PurchaseOrder order : children) {
            if (order.reservationWorkflowId() == null) continue;
            if (coordinator.find(order.reservationWorkflowId()).status() != LocationReservationWorkflowState.CLAIMED) {
                return false;
            }
        }
        return true;
    }

    @Override
    public CheckoutResponse cancel(UUID checkoutId, String idempotencyKey) {
        return cancel(checkoutId, idempotencyKey, null);
    }

    @Override
    public CheckoutResponse cancelOwned(UUID checkoutId, String idempotencyKey, UUID leaseOwner) {
        if (leaseOwner == null) throw new OrderException(OrderException.Code.INVALID_REQUEST, "leaseOwner required");
        return cancel(checkoutId, idempotencyKey, leaseOwner);
    }

    private CheckoutResponse cancel(UUID checkoutId, String idempotencyKey, UUID leaseOwner) {
        if (checkoutId == null || idempotencyKey == null || idempotencyKey.isBlank()
                || idempotencyKey.length() > 221) {
            throw new OrderException(OrderException.Code.INVALID_REQUEST,
                    "Checkout and Idempotency-Key required");
        }
        boolean[] fenced = {false};
        boolean[] localProcessCancel = {false};
        boolean[] fenceRequired = {false};
        BuyerCheckout marked;
        // 결제 캡처 펜스는 payment 모듈 transaction이므로 checkout transaction 안에서 호출하지 않는다.
        // 펜스는 단조·멱등이라 먼저 저장해도 안전하다. 첫 pass는 펜스가 필요한 상태인지만 판정하고
        // 아무것도 바꾸지 않으며, 필요하면 펜스를 저장한 뒤 같은 transaction을 다시 실행한다.
        // 두 번째 pass도 checkout 잠금 아래에서 상태를 다시 확인하므로 그 사이 상태가 바뀌어도 안전하다.
        boolean captureFenced = false;
        while (true) {
            boolean fenceStored = captureFenced;
            fenceRequired[0] = false;
            marked = transactions.execute(status -> markCancelRequested(checkoutId, leaseOwner, fenceStored,
                    fenced, fenceRequired, localProcessCancel));
            if (!fenceRequired[0]) break;
            payments.prohibitNewCheckoutCapture(checkoutId);
            captureFenced = true;
        }
        return finishCancel(checkoutId, leaseOwner, marked, fenced[0], localProcessCancel[0]);
    }

    private BuyerCheckout markCancelRequested(UUID checkoutId, UUID leaseOwner, boolean fenceStored,
            boolean[] fenced, boolean[] fenceRequired, boolean[] localProcessCancel) {
        BuyerCheckout checkout = checkouts.findWithLockByCheckoutId(checkoutId)
                .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Checkout not found"));
        if (leaseOwner != null && !leases.holds(checkoutId, leaseOwner)) {
            fenced[0] = true;
            return checkout;
        }
        if (checkout.state() == BuyerCheckoutState.PAID) {
            throw new OrderException(OrderException.Code.CONFLICT,
                    "Paid checkouts use the Seller order refund path");
        }
        if (checkout.state() == BuyerCheckoutState.RESERVED
                || checkout.state() == BuyerCheckoutState.RESERVATION_PENDING) {
            List<PurchaseOrder> children = orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId);
            if (children.stream().anyMatch(order -> order.reservationWorkflowId() != null)) {
                for (PurchaseOrder order : children) {
                    order.updateState(OrderState.CANCEL_PENDING, order.paymentAttemptId(), clock.instant());
                }
                checkout.update(BuyerCheckoutState.CANCEL_PENDING, checkout.totalWon(), clock.instant());
                return checkout;
            }
            for (PurchaseOrder order : children) {
                order.updateState(OrderState.CANCEL_PENDING, order.paymentAttemptId(), clock.instant());
            }
            checkout.update(BuyerCheckoutState.CANCEL_PENDING, checkout.totalWon(), clock.instant());
            localProcessCancel[0] = true;
            return checkout;
        }
        if (checkout.state() == BuyerCheckoutState.PAYMENT_PENDING
                || checkout.state() == BuyerCheckoutState.PAYMENT_UNKNOWN
                || checkout.state() == BuyerCheckoutState.CANCEL_PENDING) {
            if (!fenceStored) {
                fenceRequired[0] = true;
                return checkout;
            }
            List<PurchaseOrder> children = orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId);
            for (PurchaseOrder order : children) {
                if (!order.state().isTerminal()) {
                    order.updateState(OrderState.CANCEL_PENDING, order.paymentAttemptId(), clock.instant());
                }
            }
            checkout.update(BuyerCheckoutState.CANCEL_PENDING, checkout.totalWon(), clock.instant());
        }
        return checkout;
    }

    private CheckoutResponse finishCancel(UUID checkoutId, UUID leaseOwner, BuyerCheckout marked,
            boolean fenced, boolean localProcessCancel) {
        if (fenced) return toResponse(marked);
        if (localProcessCancel) {
            checkoutProcess.schedule(checkoutId, null, PaymentProcessOutcome.CANCELLED, clock.instant());
            checkoutProcess.process(checkoutId);
            return find(checkoutId);
        }
        if (marked.state() == BuyerCheckoutState.CANCELLED
                || marked.state() == BuyerCheckoutState.FAILED
                || marked.state() == BuyerCheckoutState.EXPIRED) {
            return toResponse(marked);
        }
        if (checkoutHasRemoteReservation(checkoutId)) {
            PaymentResponse currentPayment = payments.findCheckout(checkoutId);
            if (currentPayment == null || currentPayment.state() == PaymentState.NOT_STARTED) {
                return completeCancellationProcess(marked);
            }
        }
        PaymentResponse currentPayment = payments.findCheckout(checkoutId);
        if (noProviderWork(currentPayment)) {
            // 결제 시도가 없거나 NOT_STARTED 다.
            //
            // 그대로 예약을 풀면 안 된다: submit 은 checkout 잠금을 놓은 뒤 provider 를 호출하므로,
            // 이 순간 NOT_STARTED 로 보여도 곧 승인·캡처될 수 있다. 캡처가 이기면 재고는 이미 풀린
            // 채 결제만 성사된다(CheckoutBehaviorTest#capturedPaymentWinsCancellationRaceAndIsRecorded).
            //
            // 그래서 결제 시도 행에 펜스를 건다. abandonUnstartedCheckout 은 시도 행을 잠그고
            // NOT_STARTED 일 때만 종결한다. submitCheckout 의 시작 가드와 reservePhase 가 같은 행을
            // 확인하므로, 펜스가 성공하면 provider 호출은 일어나지 않는다. 그때에만 예약을 풀고
            // CANCELLED 로 닫는다. 펜스가 실패하면 provider 단계가 이미 시작된 것이므로 예약을 유지하고
            // CANCEL_PENDING 으로 두어 provider 결과(void/캡처)로 수렴시킨다.
            if (payments.abandonUnstartedCheckout(checkoutId)) {
                if (checkoutHasRemoteReservation(checkoutId)) {
                    return completeCancellationProcess(marked);
                }
                return toResponse(closeCancellationWithoutProviderWork(checkoutId, leaseOwner));
            }
            return toResponse(marked);
        }
        return completeCheckoutProcess(checkoutId, currentPayment);
    }

    @Override
    public CheckoutResponse compensateOwned(UUID checkoutId, UUID leaseOwner) {
        if (checkoutId == null || leaseOwner == null) {
            throw new OrderException(OrderException.Code.INVALID_REQUEST, "Checkout and lease owner required");
        }
        if (!leases.holds(checkoutId, leaseOwner)) return find(checkoutId);
        LocationReservationService coordinator = locationReservations.orElse(null);
        if (coordinator == null) return find(checkoutId);
        List<PurchaseOrder> children = transactions.execute(status ->
                orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId));
        if (children.isEmpty() || children.stream().anyMatch(order -> order.reservationWorkflowId() == null)) {
            return find(checkoutId);
        }
        PaymentResponse payment = payments.findCheckout(checkoutId);
        if (payment == null || payment.state() != PaymentState.CAPTURED) return find(checkoutId);
        BuyerCheckout current = transactions.execute(status -> requireCheckout(checkoutId));
        if (current.state() != BuyerCheckoutState.INVENTORY_CLAIM_PENDING) return find(checkoutId);
        if (!remoteClaimsReleased(coordinator, children)) return find(checkoutId);
        // 원격 해제 중 다른 경로가 claim을 확정해 PAID로 바뀌었으면 환불하지 않는다.
        if (transactions.execute(status -> requireCheckout(checkoutId)).state()
                != BuyerCheckoutState.INVENTORY_CLAIM_PENDING) return find(checkoutId);
        List<UUID> operations = orderRefunds.prepareClaimRejectedRefunds(checkoutId);
        for (UUID operationId : operations) {
            try {
                payments.retryRefundOperation(operationId);
                orderRefunds.reconcilePayPalRefundResult(operationId);
            } catch (PaymentException | OrderException ignored) {
                // 결제 복구 job이 같은 operation을 다시 시도한다. 상태를 FAILED로 확정하지 않는다.
            }
        }
        List<OrderRefundPaymentStatus> refundStatuses = orderRefunds.claimRejectedRefundStatuses(checkoutId);
        if (refundStatuses.stream().anyMatch(status -> status == OrderRefundPaymentStatus.FAILED)) {
            warnCompensationBlocked(checkoutId, "REFUND_FAILED");
        }
        if (refundStatuses.stream().anyMatch(status -> status != OrderRefundPaymentStatus.COMPLETED)) {
            return find(checkoutId);
        }
        UUID attemptId = payment.attemptId();
        Boolean compensated = transactions.execute(status -> {
            BuyerCheckout checkout = checkouts.findWithLockByCheckoutId(checkoutId)
                    .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Checkout not found"));
            if (!leases.holds(checkoutId, leaseOwner)
                    || checkout.state() != BuyerCheckoutState.INVENTORY_CLAIM_PENDING) return false;
            Instant now = clock.instant();
            boolean expired = checkout.cancellationTarget() == BuyerCheckoutState.EXPIRED;
            BuyerCheckoutState terminalCheckout = expired
                    ? BuyerCheckoutState.EXPIRED : BuyerCheckoutState.FAILED;
            OrderState terminalOrder = expired ? OrderState.EXPIRED : OrderState.FAILED;
            for (PurchaseOrder order : orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId)) {
                if (order.state() == OrderState.INVENTORY_CLAIM_PENDING) {
                    releaseCouponReservation(order, now);
                    order.updateState(terminalOrder, attemptId, now);
                }
            }
            checkout.update(terminalCheckout, checkout.totalWon(), now);
            return true;
        });
        // owner 적용 표시는 payment 소유 transaction이다. 주문 쪽 terminal 확정이 먼저 commit된 뒤 별도로
        // 표시한다. 이 호출이 실패하면 복구 job은 APPLY 대기로 남고, markOwnerApplied는 멱등이다.
        if (Boolean.TRUE.equals(compensated) && attemptId != null) payments.markOwnerApplied(attemptId);
        return find(checkoutId);
    }

    private void warnCompensationBlocked(UUID checkoutId, String reason) {
        long now = System.nanoTime();
        long next = nextCompensationLogNanos.get();
        if ((next == 0 || now - next >= 0) && nextCompensationLogNanos.compareAndSet(next,
                now + COMPENSATION_LOG_INTERVAL_NANOS)) {
            LOGGER.warn("Checkout claim compensation blocked checkoutId={} reason={}", checkoutId, reason);
        }
    }

    /**
     * claim 보상은 원격 workflow가 이미 영구 종결되고 모든 location이 해제된 경우에만 시작한다(ADR-0130).
     * 여기서 cancel을 호출하면 아직 RESERVED인 정상 예약을 해제한 뒤 환불까지 진행하므로 금지한다.
     */
    private boolean remoteClaimsReleased(LocationReservationService coordinator, List<PurchaseOrder> children) {
        for (PurchaseOrder order : children) {
            var current = coordinator.find(order.reservationWorkflowId());
            boolean terminal = current.status() == LocationReservationWorkflowState.FAILED
                    || current.status() == LocationReservationWorkflowState.CANCELLED;
            boolean released = !current.locations().isEmpty()
                    && current.locations().stream().allMatch(location ->
                    location.status() == LocationReservationState.RELEASED
                            || location.status() == LocationReservationState.FAILED);
            if (!terminal || !released) return false;
        }
        return true;
    }

    @Override
    public CheckoutResponse cancelFromProvider(UUID checkoutId, String cancelToken) {
        if (checkoutId == null || cancelToken == null || cancelToken.isBlank()
                || !payments.matchesCheckoutCancelToken(checkoutId, cancelToken)) {
            throw new OrderException(OrderException.Code.INVALID_REQUEST,
                    "Checkout and matching provider cancellation state required");
        }
        return cancel(checkoutId, "paypal-cancel:" + checkoutId + ":" + cancelToken);
    }

    @Override
    public CheckoutResponse find(UUID checkoutId) {
        BuyerCheckout checkout = transactions.execute(status -> requireCheckout(checkoutId));
        return toResponse(checkout);
    }

    private CheckoutResponse applyPaymentResult(UUID checkoutId, PaymentResponse snapshot, UUID leaseOwner) {
        if (snapshot == null || !checkoutId.equals(snapshot.checkoutId())) {
            throw new OrderException(OrderException.Code.CONFLICT, "Payment result does not match checkout");
        }
        return applyPaymentResultProcess(checkoutId, snapshot, leaseOwner);
    }

    private CheckoutResponse applyPaymentResultProcess(UUID checkoutId, PaymentResponse snapshot, UUID leaseOwner) {
        PaymentResponse payment = Objects.requireNonNullElse(payments.findCheckout(checkoutId), snapshot);
        BuyerCheckout preview = transactions.execute(status -> requireCheckout(checkoutId));
        List<PurchaseOrder> previewChildren = transactions.execute(status ->
                orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId));
        if (previewChildren.isEmpty()) {
            throw new OrderException(OrderException.Code.CONFLICT, "Checkout has no orders");
        }
        boolean cancellationRequested = preview.state() == BuyerCheckoutState.CANCEL_PENDING
                || preview.state() == BuyerCheckoutState.CANCELLED;
        boolean terminal = preview.state() == BuyerCheckoutState.FAILED
                || preview.state() == BuyerCheckoutState.CANCELLED
                || preview.state() == BuyerCheckoutState.EXPIRED;
        if (terminal && previewChildren.stream().allMatch(order -> order.state().isTerminal())
                && orderRefunds.hasClaimRejectedRefund(checkoutId)) {
            return find(checkoutId);
        }
        PaymentProcessOutcome outcome = checkoutOutcome(payment, cancellationRequested,
                preview.cancellationTarget());
        if (outcome == null) {
            transactions.executeWithoutResult(status -> {
                BuyerCheckout checkout = checkouts.findWithLockByCheckoutId(checkoutId)
                        .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Checkout not found"));
                if (leaseOwner != null && !leases.holds(checkoutId, leaseOwner)) return;
                List<PurchaseOrder> children = orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId);
                Instant now = clock.instant();
                boolean cancel = checkout.state() == BuyerCheckoutState.CANCEL_PENDING
                        || checkout.state() == BuyerCheckoutState.CANCELLED;
                OrderState childState;
                BuyerCheckoutState checkoutState;
                if (payment.state() == PaymentState.DECLINED || payment.state() == PaymentState.VOIDED) {
                    childState = OrderState.PAYMENT_VOID_PENDING;
                    checkoutState = cancel ? BuyerCheckoutState.CANCEL_PENDING : BuyerCheckoutState.PAYMENT_PENDING;
                } else if (cancel) {
                    childState = payment.state() == PaymentState.VOID_PENDING
                            ? OrderState.PAYMENT_VOID_PENDING : OrderState.CANCEL_PENDING;
                    checkoutState = BuyerCheckoutState.CANCEL_PENDING;
                } else {
                    childState = switch (payment.state()) {
                        case UNKNOWN -> OrderState.PAYMENT_UNKNOWN;
                        case VOID_PENDING -> OrderState.PAYMENT_VOID_PENDING;
                        default -> OrderState.PAYMENT_PENDING;
                    };
                    checkoutState = payment.state() == PaymentState.UNKNOWN
                            ? BuyerCheckoutState.PAYMENT_UNKNOWN : BuyerCheckoutState.PAYMENT_PENDING;
                }
                for (PurchaseOrder order : children) order.updateState(childState, payment.attemptId(), now);
                checkout.update(checkoutState, checkout.totalWon(), now);
            });
            return find(checkoutId);
        }
        boolean[] fenced = {false};
        transactions.executeWithoutResult(status -> {
            BuyerCheckout checkout = checkouts.findWithLockByCheckoutId(checkoutId)
                    .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Checkout not found"));
            if (leaseOwner != null && !leases.holds(checkoutId, leaseOwner)) {
                fenced[0] = true;
                return;
            }
            List<PurchaseOrder> children = orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId);
            if (checkout.state() == BuyerCheckoutState.FAILED
                    || checkout.state() == BuyerCheckoutState.CANCELLED
                    || checkout.state() == BuyerCheckoutState.EXPIRED) {
                if (children.stream().allMatch(order -> order.state().isTerminal())
                        && orderRefunds.hasClaimRejectedRefund(checkoutId)) return;
            }
            checkoutProcess.schedule(checkoutId, payment.attemptId(), outcome, clock.instant());
        });
        if (fenced[0]) return find(checkoutId);
        checkoutProcess.process(checkoutId);
        return find(checkoutId);
    }

    private static PaymentProcessOutcome checkoutOutcome(PaymentResponse payment, boolean cancellationRequested,
            BuyerCheckoutState cancellationTarget) {
        return switch (payment.state()) {
            case CAPTURED -> PaymentProcessOutcome.PAID;
            case DECLINED, VOIDED -> {
                if (payment.authorizationActive()) yield null;
                if (!cancellationRequested) yield PaymentProcessOutcome.FAILED;
                yield cancellationTarget == BuyerCheckoutState.EXPIRED
                        ? PaymentProcessOutcome.EXPIRED : PaymentProcessOutcome.CANCELLED;
            }
            default -> null;
        };
    }

    @Override
    public int expireDueCheckouts() {
        // Same reasoning as expireDueOrders: one replica per tick, others skip.
        if (expirySweepLock == null) return sweepExpiredCheckouts();
        return expirySweepLock.runExclusive("checkouts", this::sweepExpiredCheckouts).orElse(0);
    }

    private int sweepExpiredCheckouts() {
        Instant now = clock.instant();
        long deadline = System.nanoTime() + expirySweep.timeBudget().toNanos();
        List<UUID> due = orders.findExpiredCheckoutIds(
                OrderState.RESERVED, now, Limit.of(expirySweep.batchSize()));
        int expired = 0;
        for (UUID checkoutId : due) {
            if (System.nanoTime() >= deadline) break;
            try {
                boolean[] processManaged = {false};
                Integer changed = transactions.execute(status -> {
                    BuyerCheckout checkout = checkouts.findWithLockByCheckoutId(checkoutId)
                            .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Checkout not found"));
                    if (checkout.state() != BuyerCheckoutState.RESERVED) {
                        return 0;
                    }
                    Instant sweepNow = clock.instant();
                    List<PurchaseOrder> children = orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId);
                    if (children.isEmpty() || children.stream().anyMatch(order -> order.state() != OrderState.RESERVED
                            || order.checkoutExpiresAt() == null || sweepNow.isBefore(order.checkoutExpiresAt()))) {
                        return 0;
                    }
                    checkout.markExpiryCancellation();
                    for (PurchaseOrder order : children) {
                        order.updateState(OrderState.CANCEL_PENDING, order.paymentAttemptId(), sweepNow);
                    }
                    checkout.update(BuyerCheckoutState.CANCEL_PENDING, checkout.totalWon(), sweepNow);
                    processManaged[0] = true;
                    return 1;
                });
                if (processManaged[0]) {
                    checkoutProcess.schedule(checkoutId, null, PaymentProcessOutcome.EXPIRED, clock.instant());
                    if (checkoutProcess.process(checkoutId)) expired += 1;
                    continue;
                }
                expired += changed == null ? 0 : changed;
            } catch (RuntimeException failure) {
                // 한 checkout의 원격 해제·잠금 실패가 같은 sweep의 다른 만료 checkout을 막지 않게 한다.
                LOGGER.warn("Checkout expiry sweep failed checkoutId={} failureType={}",
                        checkoutId, failure.getClass().getSimpleName());
            }
        }
        return expired;
    }

    private CheckoutResponse completeCancellationProcess(BuyerCheckout checkout) {
        PaymentProcessOutcome outcome = checkout.cancellationTarget() == BuyerCheckoutState.EXPIRED
                ? PaymentProcessOutcome.EXPIRED : PaymentProcessOutcome.CANCELLED;
        checkoutProcess.schedule(checkout.checkoutId(), null, outcome, clock.instant());
        checkoutProcess.process(checkout.checkoutId());
        return find(checkout.checkoutId());
    }

    private CheckoutResponse completeCheckoutProcess(UUID checkoutId, PaymentResponse payment) {
        BuyerCheckout checkout = transactions.execute(status -> requireCheckout(checkoutId));
        PaymentProcessOutcome outcome = payment.state() == PaymentState.CAPTURED
                ? PaymentProcessOutcome.PAID
                : checkout.cancellationTarget() == BuyerCheckoutState.EXPIRED
                        ? PaymentProcessOutcome.EXPIRED : PaymentProcessOutcome.CANCELLED;
        checkoutProcess.schedule(checkoutId, payment.attemptId(), outcome, clock.instant());
        checkoutProcess.process(checkoutId);
        return find(checkoutId);
    }

    private boolean checkoutHasRemoteReservation(UUID checkoutId) {
        List<PurchaseOrder> children = transactions.execute(status ->
                orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId));
        return children != null && children.stream().anyMatch(order -> order.reservationWorkflowId() != null);
    }
    private CheckoutResponse finishRemoteCancellation(UUID checkoutId,
                                                      BuyerCheckoutState terminalCheckout,
                                                      OrderState terminalOrder, UUID leaseOwner) {
        LocationReservationService coordinator = locationReservations.orElse(null);
        if (coordinator == null) return find(checkoutId);
        List<PurchaseOrder> children = transactions.execute(status ->
                orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId));
        if (children == null || children.isEmpty()
                || children.stream().anyMatch(order -> order.reservationWorkflowId() == null)) {
            return find(checkoutId);
        }
        boolean released = true;
        for (PurchaseOrder order : children) {
            var response = coordinator.cancel(order.reservationWorkflowId());
            boolean terminal = response.status() == LocationReservationWorkflowState.FAILED || response.status() == LocationReservationWorkflowState.CANCELLED;
            boolean allReleased = !response.locations().isEmpty()
                    && response.locations().stream().allMatch(location -> location.status() == LocationReservationState.RELEASED);
            if (!terminal && !allReleased) released = false;
        }
        if (!released) return find(checkoutId);
        transactions.execute(status -> {
            BuyerCheckout checkout = checkouts.findWithLockByCheckoutId(checkoutId)
                    .orElseThrow(() -> new OrderException(
                            OrderException.Code.NOT_FOUND, "Checkout not found"));
            if (leaseOwner != null && !leases.holds(checkoutId, leaseOwner)) return null;
            if (checkout.state() != BuyerCheckoutState.CANCEL_PENDING) return null;
            boolean expired = checkout.cancellationTarget() == BuyerCheckoutState.EXPIRED;
            Instant now = clock.instant();
            List<PurchaseOrder> current = orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId);
            for (PurchaseOrder order : current) {
                if (order.state() != OrderState.CANCELLED && order.state() != OrderState.FAILED
                        && order.state() != OrderState.EXPIRED) {
                    releaseCouponReservation(order, now);
                    order.updateState(expired ? OrderState.EXPIRED : terminalOrder, order.paymentAttemptId(), now);
                }
            }
            checkout.update(expired ? BuyerCheckoutState.EXPIRED : terminalCheckout, checkout.totalWon(), now);
            return null;
        });
        return find(checkoutId);
    }
    private void redeemCouponReservation(PurchaseOrder order, Instant at) {
        if (order.sellerCouponId() != null) {
            sellerCoupons.redeemRedemption(order.sellerId(), order.sellerCouponId(), order.orderId(), at);
        }
    }

    private static boolean noProviderWork(PaymentResponse payment) {
        return payment == null || payment.state() == PaymentState.NOT_STARTED;
    }

    /**
     * PSP 에 보낸 작업이 없는 취소를 닫는다. checkout 행을 잠그고 다시 확인한 뒤에만 해제한다.
     *
     * <p>이미 terminal 이면 아무것도 하지 않는다(재시도 멱등). 취소 요청 상태가 아니면 건드리지
     * 않는다 — 잠금을 기다리는 사이 다른 흐름이 상태를 바꿨을 수 있다.
     */
    private BuyerCheckout closeCancellationWithoutProviderWork(UUID checkoutId, UUID leaseOwner) {
        boolean[] processManaged = {false};
        BuyerCheckout closed = Objects.requireNonNull(transactions.execute(status -> {
            BuyerCheckout checkout = checkouts.findWithLockByCheckoutId(checkoutId)
                    .orElseThrow(() -> new OrderException(OrderException.Code.NOT_FOUND, "Checkout not found"));
            if (leaseOwner != null && !leases.holds(checkoutId, leaseOwner)) return checkout;
            if (checkout.state() != BuyerCheckoutState.CANCEL_PENDING) return checkout;
            Instant now = clock.instant();
            List<PurchaseOrder> children = orders.findAllByCheckoutIdOrderBySellerIdAsc(checkoutId);
            if (children.stream().anyMatch(order -> order.reservationWorkflowId() != null)) {
                // 원격 예약은 로컬 inventory.releaseAll 대상이 아니다. 호출자가 finishRemoteCancellation을 맡는다.
                return checkout;
            }
            processManaged[0] = true;
            return checkout;
        }));
        if (!processManaged[0]) return closed;
        checkoutProcess.schedule(checkoutId, null, PaymentProcessOutcome.CANCELLED, clock.instant());
        checkoutProcess.process(checkoutId);
        return Objects.requireNonNull(transactions.execute(status -> requireCheckout(checkoutId)));
    }

    private void releaseCouponReservation(PurchaseOrder order, Instant at) {
        if (order.sellerCouponId() != null) {
            sellerCoupons.releaseRedemption(order.sellerId(), order.sellerCouponId(), order.orderId(), at);
        }
    }

    private BuyerCheckout requireCheckout(UUID checkoutId) {
        return checkouts.findById(checkoutId).orElseThrow(
                () -> new OrderException(OrderException.Code.NOT_FOUND, "Checkout not found"));
    }

    private CheckoutResponse toResponse(BuyerCheckout checkout) {
        PaymentResponse payment = payments.findCheckout(checkout.checkoutId());
        List<PurchaseOrder> childOrders = orders.findAllByCheckoutIdOrderBySellerIdAsc(checkout.checkoutId());
        List<UUID> childOrderIds = childOrders.stream().map(PurchaseOrder::orderId).toList();
        Map<UUID, List<InventoryResponse.Reservation>> reservationsByOrder = childOrderIds.isEmpty()
                ? Map.of() : inventory.findReservationsByOrderIds(childOrderIds);
        Map<UUID, List<OrderItem>> itemsByOrder = childOrderIds.isEmpty()
                ? Map.of() : items.findAllByOrderIds(childOrderIds).stream()
                        .collect(Collectors.groupingBy(item -> item.order().orderId()));
        List<OrderViewResponse.Order> childResponses = childOrders.stream()
                .map(order -> toResponse(order, payment,
                        reservationsByOrder.getOrDefault(order.orderId(), List.of()),
                        itemsByOrder.getOrDefault(order.orderId(), List.of())))
                .toList();
        return new CheckoutResponse(checkout.checkoutId(), checkout.buyerRef(), checkout.state(),
                checkout.totalWon(), childResponses, payment == null ? null : payment.attemptId(),
                payment == null ? PaymentState.NOT_STARTED : payment.state(),
                payment == null ? null : payment.approvalUrl());
    }
    private OrderViewResponse.Order toResponse(PurchaseOrder order, PaymentResponse payment,
            List<InventoryResponse.Reservation> reservations, List<OrderItem> orderItems) {
        PaymentState paymentState = payment == null ? PaymentState.NOT_STARTED : payment.state();
        List<OrderViewResponse.Item> itemResponses = orderItems.stream()
                .map(item -> new OrderViewResponse.Item(item.orderItemId(), item.productId(), item.sellerId(),
                        item.skuId(), item.productName(), item.quantity(), item.unitPriceWon(),
                        item.couponDiscountWon(), item.lineTotalWon()))
                .toList();
        long total = 0;
        for (OrderItem item : orderItems) {
            total = Math.addExact(total, item.lineTotalWon());
        }
        ReservationStatus inventoryState = reservations.isEmpty() ? null : reservations.get(0).status();
        return new OrderViewResponse.Order(order.orderId(), order.campaignId(), order.ticketId(), order.paymentAttemptId(),
                order.state(), order.checkoutExpiresAt(), inventoryState, paymentState, null, order.source(),
                order.fulfillmentLocationId(), itemResponses, total, order.sellerCouponCode(),
                order.couponDiscountWon());
    }
}

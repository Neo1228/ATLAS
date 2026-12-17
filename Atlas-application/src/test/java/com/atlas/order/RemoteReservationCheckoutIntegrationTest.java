package com.atlas.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerCouponService;
import com.atlas.catalog.service.SellerService;
import com.atlas.inventory.service.InventoryCapacityAdjustmentService;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.dto.request.OrderRequest;
import com.atlas.order.dto.request.SellerCouponRequest;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.model.BuyerCheckoutState;
import com.atlas.order.model.LocationReservationWorkflowState;
import com.atlas.order.repository.LocationRestockRepository;
import com.atlas.order.service.CartCheckoutService;
import com.atlas.order.service.CheckoutFinalizationService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.service.LocationReservationService;
import com.atlas.order.service.LocationRestockService;
import com.atlas.order.service.OrderFulfillmentService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.order.service.OrderReturnService;
import com.atlas.order.service.OrderShipmentService;
import com.atlas.order.model.PaymentProcessOutcome;
import com.atlas.order.service.CheckoutPaymentProcessService;
import com.atlas.payment.PayPalIntegrationTestSupport;
import com.atlas.payment.dto.response.PaymentResponse;
import com.atlas.payment.service.PaymentService;
import com.atlas.support.SharedPostgresContainer;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.QueueDispatcher;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

/**
 * 원격 location 예약을 켠 Buyer checkout의 정상·불확실·거절·취소 경로를 검증한다.
 * 원격 inventory-location은 MockWebServer로 대체하고, 주문 DB는 PostgreSQL을 사용한다.
 */
@Testcontainers
@AutoConfigureMockMvc(addFilters = false)
@SpringBootTest
class RemoteReservationCheckoutIntegrationTest extends PayPalIntegrationTestSupport {
    // fixture마다 location 하나를 소비한다. 테스트 추가로 풀이 바닥나지 않도록 고정 UUID를 순번에서 생성한다.
    private static final UUID[] LOCATIONS = IntStream.rangeClosed(1, 40)
            .mapToObj(index -> new UUID(0x7000L, index)).toArray(UUID[]::new);
    private static final String SERVICE_TOKEN = "integration-checkout-service-token-32bytes";
    private static final MockWebServer INVENTORY = startServer();
    private static int nextLocation;

    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    @DynamicPropertySource
    static void applicationProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.payment.recovery.worker.enabled", () -> "false");
        properties.add("atlas.payment.paypal.webhook-retry.worker.enabled", () -> "false");
        properties.add("atlas.order-inventory-reservation.enabled", () -> "true");
        properties.add("atlas.order-inventory-reservation.recovery.worker-enabled", () -> "false");
        properties.add("atlas.order-inventory-reservation.api-token", () -> SERVICE_TOKEN);
        properties.add("atlas.order-inventory-reservation.service-token", () -> SERVICE_TOKEN);
        properties.add("atlas.order-inventory-reservation.location-endpoints", () -> endpointConfiguration());
        properties.add("atlas.order-inventory-reservation.read-timeout", () -> "PT6S");
        properties.add("atlas.order-inventory-reservation.recovery.base-backoff", () -> "PT1S");
        properties.add("atlas.checkout.payment-process.enabled", () -> "true");
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper mapper;
    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private InventoryCapacityAdjustmentService adjustments;
    @Autowired private CheckoutPaymentService checkoutPayments;
    @Autowired private LocationReservationService coordinator;
    @Autowired private CheckoutPaymentProcessService checkoutProcesses;
    @Autowired private PaymentService payments;
    @Autowired private CheckoutFinalizationService finalizer;

    @Autowired
    private LocationRestockRepository restockRepository;
    @Autowired CartCheckoutService cartCheckouts;
    @Autowired SellerCouponService coupons;
    @Autowired OrderRefundService refunds;
    @Autowired LocationRestockService restocks;
    @Autowired InventoryService inventory;
    @Autowired OrderFulfillmentService fulfillments;
    @Autowired OrderReturnService returns;
    @Autowired OrderShipmentService shipments;

    @AfterAll
    static void shutdownInventoryStub() throws IOException {
        INVENTORY.shutdown();
    }

    @BeforeEach
    void drainInventoryStub() throws InterruptedException {
        // 이전 테스트가 소비하지 않은 응답이 다음 테스트로 새지 않도록 응답 queue도 새로 만든다.
        availabilityStatus = 200;
        availableQuantity = 100;
        INVENTORY.setDispatcher(new StockAwareDispatcher());
        while (takeCommand(0, TimeUnit.MILLISECONDS) != null) {
            // 이전 테스트에서 소비되지 않은 요청을 제거한다.
        }
    }

    @AfterEach
    void discardUnconsumedInventoryRequests() throws InterruptedException {
        int idlePolls = 0;
        while (idlePolls < 3) {
            RecordedRequest request = INVENTORY.takeRequest(100, TimeUnit.MILLISECONDS);
            if (request == null) {
                idlePolls++;
                continue;
            }
            idlePolls = 0;
            INVENTORY.enqueue(new MockResponse().setResponseCode(503));
        }
        INVENTORY.setDispatcher(new CleanupDispatcher());
    }
    @Test
    void remoteReservationPromotesCheckoutWithoutLocalReservation() throws Exception {
        Fixture fixture = fixture("remote-reserved");
        UUID remoteReservationId = UUID.randomUUID();
        INVENTORY.enqueue(reserved(remoteReservationId));

        CheckoutResponse checkout = checkout(fixture.buyer());

        assertThat(checkout.state()).isEqualTo(BuyerCheckoutState.RESERVED);
        assertThat(orderStates(checkout.checkoutId())).isEqualTo("RESERVED");
        assertThat(workflowStates(checkout.checkoutId())).isEqualTo("RESERVED");
        assertThat(localReservations(fixture)).isZero();
        assertThat(cartItemCount(fixture.buyer())).isZero();
        RecordedRequest request = takeCommand(5, TimeUnit.SECONDS);
        assertThat(request.getPath()).endsWith("/fulfillment-locations/" + fixture.locationId() + "/reservations");
        assertThat(request.getBody().readUtf8()).contains(fixture.sellerId().toString(), fixture.sku());
    }

    @Test
    void expiryCancellationRetainsExpiredTargetAfterTransientFailure() throws Exception {
        Fixture fixture = fixture("expiry-recovery");
        String code = "REMOTE" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        Instant now = Instant.now();
        coupons.create(fixture.sellerId(), code, 10, now.minus(Duration.ofMinutes(1)),
                now.plus(Duration.ofHours(1)), 1L);
        UUID remoteId = UUID.randomUUID();
        INVENTORY.enqueue(reserved(remoteId));
        CheckoutResponse checkout = cartCheckouts.checkout(fixture.buyer(), "expiry-" + UUID.randomUUID(),
                List.of(new SellerCouponRequest(fixture.sellerId(), code)));
        jdbc.update("UPDATE purchase_order SET checkout_expires_at = now() - interval '1 second' WHERE checkout_id = ?",
                checkout.checkoutId());
        INVENTORY.enqueue(new MockResponse().setResponseCode(503));

        checkoutPayments.expireDueCheckouts();

        assertThat(checkoutState(checkout.checkoutId())).isEqualTo("CANCEL_PENDING");
        assertThat(coupons.find(fixture.sellerId(), code).reservedCount()).isEqualTo(1L);
        INVENTORY.enqueue(cancelled(remoteId));
        makeWorkflowsDue(checkout.checkoutId());
        coordinator.recoverDue(10);
        finalizer.finalizeDue(10);
        assertThat(checkoutState(checkout.checkoutId())).isEqualTo("EXPIRED");
        assertThat(orderStates(checkout.checkoutId())).isEqualTo("EXPIRED");
        assertThat(workflowStates(checkout.checkoutId())).isEqualTo("CANCELLED");
        assertThat(coupons.find(fixture.sellerId(), code).reservedCount()).isZero();
    }


    @Test
    void missingWorkflowMappingFailsTheCheckoutInsteadOfBlockingTheFinalizerQueue() throws Exception {
        Fixture fixture = fixture("missing-workflow");
        INVENTORY.enqueue(new MockResponse().setResponseCode(503));
        CheckoutResponse pending = checkout(fixture.buyer());
        jdbc.update("UPDATE purchase_order SET reservation_workflow_id = NULL WHERE checkout_id = ?",
                pending.checkoutId());

        assertThat(finalizer.finalizeDue(10)).isEqualTo(1);

        assertThat(checkoutState(pending.checkoutId())).isEqualTo("FAILED");
        assertThat(orderStates(pending.checkoutId())).isEqualTo("FAILED");
    }

    @Test
    void needsReviewWorkflowDoesNotKeepCheckoutAtTheFinalizerHead() throws Exception {
        Fixture fixture = fixture("needs-review-head");
        INVENTORY.enqueue(new MockResponse().setResponseCode(503));
        CheckoutResponse pending = checkout(fixture.buyer());
        jdbc.update("""
                UPDATE order_inventory_reservation_workflow SET workflow_state = 'NEEDS_REVIEW'
                WHERE workflow_id = (SELECT reservation_workflow_id FROM purchase_order WHERE checkout_id = ?)
                """, pending.checkoutId());

        finalizer.finalizeDue(10);

        assertThat(checkoutState(pending.checkoutId())).isEqualTo("FAILED");
        assertThat(orderStates(pending.checkoutId())).isEqualTo("FAILED");
        assertThat(workflowStates(pending.checkoutId())).isEqualTo("NEEDS_REVIEW");
    }

    @Test
    void cancellationOfPendingReservationDoesNotLeaveAReservationBehind() throws Exception {
        Fixture fixture = fixture("pending-cancel");
        INVENTORY.enqueue(new MockResponse().setResponseCode(503));
        CheckoutResponse pending = checkout(fixture.buyer());
        assertThat(pending.state()).isEqualTo(BuyerCheckoutState.RESERVATION_PENDING);

        UUID remoteId = UUID.randomUUID();
        INVENTORY.enqueue(cancelled(remoteId));
        CheckoutResponse result = checkoutPayments.cancel(pending.checkoutId(), UUID.randomUUID().toString());

        assertThat(result.state()).isEqualTo(BuyerCheckoutState.CANCELLED);
        assertThat(orderStates(pending.checkoutId())).isEqualTo("CANCELLED");
        assertThat(workflowStates(pending.checkoutId())).isEqualTo("CANCELLED");
        assertThat(cartItemCount(fixture.buyer())).isEqualTo(1);
        takeCommand(5, TimeUnit.SECONDS);
        assertThat(takeCommand(5, TimeUnit.SECONDS).getPath()).endsWith("/reservations/cancel");
    }

    /**
     * 원격 예약 모드는 RESERVED가 될 때까지 cart를 비우지 않는다. 예약 대기 중 새 Idempotency-Key로
     * 다시 checkout하면 같은 cart로 두 번째 checkout과 원격 예약이 생겼다(ADR-0113).
     */
    @Test
    void pendingRemoteCheckoutBlocksASecondCheckoutOfTheSameCartWithANewKey() throws Exception {
        Fixture fixture = fixture("pending-duplicate");
        INVENTORY.enqueue(new MockResponse().setResponseCode(503));
        CheckoutResponse pending = checkout(fixture.buyer());
        assertThat(pending.state()).isEqualTo(BuyerCheckoutState.RESERVATION_PENDING);
        assertThat(cartItemCount(fixture.buyer())).isEqualTo(1);
        INVENTORY.enqueue(new MockResponse().setResponseCode(503));

        mockMvc.perform(post("/api/buyers/{buyer}/cart/checkout", fixture.buyer())
                        .header("Idempotency-Key", "remote-duplicate-" + UUID.randomUUID()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM buyer_checkout WHERE buyer_ref = ?",
                Integer.class, fixture.buyer())).isEqualTo(1);
    }

    @Test
    void remoteRejectionReleasesCouponForAnotherCheckout() throws Exception {
        Fixture fixture = fixture("rejected-coupon");
        String code = "REMOTE" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        Instant now = Instant.now();
        coupons.create(fixture.sellerId(), code, 10, now.minus(Duration.ofMinutes(1)),
                now.plus(Duration.ofHours(1)), 1L);
        INVENTORY.enqueue(new MockResponse().setResponseCode(409)
                .setHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .setBody("{\"code\":\"INSUFFICIENT_STOCK\",\"message\":\"no stock\"}"));

        CheckoutResponse failed = cartCheckouts.checkout(fixture.buyer(), "coupon-" + UUID.randomUUID(),
                List.of(new SellerCouponRequest(fixture.sellerId(), code)));

        assertThat(failed.state()).isEqualTo(BuyerCheckoutState.FAILED);
        assertThat(coupons.find(fixture.sellerId(), code).reservedCount()).isZero();
        assertThat(coupons.find(fixture.sellerId(), code).remainingCount()).isEqualTo(1L);
        assertThat(cartItemCount(fixture.buyer())).isEqualTo(1);
        INVENTORY.enqueue(reserved(UUID.randomUUID()));
        CheckoutResponse retry = cartCheckouts.checkout(fixture.buyer(), "coupon-retry-" + UUID.randomUUID(),
                List.of(new SellerCouponRequest(fixture.sellerId(), code)));
        assertThat(retry.state()).isEqualTo(BuyerCheckoutState.RESERVED);
        assertThat(coupons.find(fixture.sellerId(), code).reservedCount()).isEqualTo(1L);
    }

    @Test
    void unconfirmedAvailabilityIsRetryableAndKeepsTheCartInsteadOfReportingNoStock() throws Exception {
        Fixture fixture = fixture("lookup-down");
        availabilityStatus = 503;

        mockMvc.perform(post("/api/buyers/{buyer}/cart/checkout", fixture.buyer())
                        .header("Idempotency-Key", "remote-checkout-" + UUID.randomUUID()))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("INVENTORY_UNAVAILABLE"));

        assertThat(cartItemCount(fixture.buyer())).isPositive();
        assertThat(takeCommand(200, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void confirmedZeroAvailabilityRemainsAConflictRatherThanARetryableOutage() throws Exception {
        Fixture fixture = fixture("zero-stock");
        availableQuantity = 0;

        mockMvc.perform(post("/api/buyers/{buyer}/cart/checkout", fixture.buyer())
                        .header("Idempotency-Key", "remote-checkout-" + UUID.randomUUID()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        assertThat(cartItemCount(fixture.buyer())).isPositive();
        assertThat(takeCommand(200, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void paypalApprovalClaimsRemoteStockBeforeCaptureAndMarksPaid() throws Exception {
        Fixture fixture = fixture("remote-paid");
        UUID reservationId = UUID.randomUUID();
        INVENTORY.enqueue(reserved(reservationId));
        CheckoutResponse reserved = checkout(fixture.buyer());
        takeCommand(5, TimeUnit.SECONDS);
        int capturesBefore = captureRequestCount();
        INVENTORY.enqueue(transitioned(reservationId, "CLAIMED"));

        CheckoutResponse paid = payAndApprove(reserved.checkoutId());

        assertThat(paid.state()).isEqualTo(BuyerCheckoutState.PAID);
        assertThat(orderStates(reserved.checkoutId())).isEqualTo("PAID");
        assertThat(workflowStates(reserved.checkoutId())).isEqualTo("CLAIMED");
        assertThat(jdbc.queryForObject(
                "SELECT status FROM checkout_payment_process WHERE checkout_id = ?",
                String.class, reserved.checkoutId())).isEqualTo("DONE");
        assertThat(captureRequestCount() - capturesBefore).isEqualTo(1);
        assertThat(localReservations(fixture)).isZero();
        assertThat(takeCommand(5, TimeUnit.SECONDS).getPath())
                .endsWith("/reservations/" + reservationId + "/claim");
    }

    @Test
    void capturedRemoteCheckoutWithPendingClaimDefersThenCompletesAfterClaim() throws Exception {
        Fixture fixture = fixture("remote-defer");
        UUID reservationId = UUID.randomUUID();
        INVENTORY.enqueue(reserved(reservationId));
        CheckoutResponse reserved = checkout(fixture.buyer());
        takeCommand(5, TimeUnit.SECONDS);
        PaymentResponse attempt = payments.prepareCheckout(reserved.checkoutId(),
                BigDecimal.valueOf(reserved.totalWon()));
        checkoutProcesses.schedule(reserved.checkoutId(), attempt.attemptId(),
                PaymentProcessOutcome.PAID, Instant.now());

        assertThat(checkoutProcesses.process(reserved.checkoutId())).isFalse();
        assertThat(checkoutState(reserved.checkoutId())).isEqualTo("INVENTORY_CLAIM_PENDING");
        assertThat(jdbc.queryForObject(
                "SELECT status FROM checkout_payment_process WHERE checkout_id = ?",
                String.class, reserved.checkoutId())).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM settlement_journal WHERE checkout_id = ?",
                Integer.class, reserved.checkoutId())).isEqualTo(1);

        UUID workflowId = jdbc.queryForObject(
                "SELECT reservation_workflow_id FROM purchase_order WHERE checkout_id = ?",
                UUID.class, reserved.checkoutId());
        INVENTORY.enqueue(transitioned(reservationId, "CLAIMED"));
        assertThat(coordinator.claim(workflowId)).isEqualTo(
                LocationReservationService.ClaimOutcome.CLAIMED);
        jdbc.update("""
                UPDATE checkout_payment_process SET next_attempt_at = now() - interval '1 second'
                WHERE checkout_id = ?
                """, reserved.checkoutId());
        assertThat(checkoutProcesses.process(reserved.checkoutId())).isTrue();
        assertThat(checkoutState(reserved.checkoutId())).isEqualTo("PAID");
        assertThat(jdbc.queryForObject(
                "SELECT status FROM checkout_payment_process WHERE checkout_id = ?",
                String.class, reserved.checkoutId())).isEqualTo("DONE");
    }

    @Test
    void remoteCancellationProcessReleasesReservationAndFinalizesCheckout() throws Exception {
        Fixture fixture = fixture("remote-cancel-process");
        UUID reservationId = UUID.randomUUID();
        INVENTORY.enqueue(reserved(reservationId));
        CheckoutResponse reserved = checkout(fixture.buyer());
        takeCommand(5, TimeUnit.SECONDS);
        checkoutProcesses.schedule(reserved.checkoutId(), null, PaymentProcessOutcome.CANCELLED,
                Instant.now());
        INVENTORY.enqueue(cancelled(reservationId));

        assertThat(checkoutProcesses.process(reserved.checkoutId())).isTrue();

        assertThat(checkoutState(reserved.checkoutId())).isEqualTo("CANCELLED");
        assertThat(orderStates(reserved.checkoutId())).isEqualTo("CANCELLED");
        assertThat(workflowStates(reserved.checkoutId())).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject(
                "SELECT status FROM checkout_payment_process WHERE checkout_id = ?",
                String.class, reserved.checkoutId())).isEqualTo("DONE");
        assertThat(takeCommand(5, TimeUnit.SECONDS).getPath())
                .endsWith("/reservations/cancel");
    }

    @Test
    void repeatedReturnWhileRemoteClaimIsOpenNeverCapturesAheadOfStock() throws Exception {
        for (String outcome : List.of("CLAIMED", "EXPIRED", "UNKNOWN")) {
            Fixture fixture = fixture("overlap-" + outcome);
            UUID remote = UUID.randomUUID();
            INVENTORY.enqueue(reserved(remote));
            UUID checkoutId = checkout(fixture.buyer()).checkoutId();
            takeCommand(5, TimeUnit.SECONDS);
            int before = captureRequestCount();
            String token = approvalToken(checkoutPayments.submit(checkoutId).paymentApprovalUrl());
            CheckoutResponse first;
            try (var executor = Executors.newSingleThreadExecutor()) {
                var inFlight = executor.submit(() -> checkoutPayments.completeApproval(checkoutId, token));
                try {
                    assertThat(takeCommand(5, TimeUnit.SECONDS).getPath()).endsWith("/claim");
                    // 첫 명령은 아직 응답이 없다. 같은 대상을 재전달해도 예약 점유를 넘어서면 안 된다.
                    CheckoutResponse repeated = checkoutPayments.completeApproval(checkoutId, token);
                    assertThat(repeated.state()).isEqualTo(BuyerCheckoutState.PAYMENT_PENDING);
                    assertThat(captureRequestCount()).isEqualTo(before);
                    assertThat(takeCommand(100, TimeUnit.MILLISECONDS)).isNull();
                } finally {
                    switch (outcome) {
                        case "CLAIMED" -> INVENTORY.enqueue(transitioned(remote, "CLAIMED"));
                        case "EXPIRED" -> {
                            INVENTORY.enqueue(conflict("RESERVATION_EXPIRED"));
                            INVENTORY.enqueue(cancelled(remote));
                        }
                        default -> INVENTORY.enqueue(new MockResponse().setResponseCode(503));
                    }
                }
                first = inFlight.get(8, TimeUnit.SECONDS);
            }
            if ("UNKNOWN".equals(outcome)) {
                assertThat(first.state()).isEqualTo(BuyerCheckoutState.PAYMENT_PENDING);
                assertThat(captureRequestCount()).isEqualTo(before);
                INVENTORY.enqueue(transitioned(remote, "CLAIMED"));
                first = checkoutPayments.reconcile(checkoutId, "resume-" + checkoutId);
                assertThat(takeCommand(5, TimeUnit.SECONDS).getPath()).endsWith("/claim");
            }
            boolean expired = "EXPIRED".equals(outcome);
            if (expired) assertThat(takeCommand(5, TimeUnit.SECONDS).getPath()).endsWith("/reservations/cancel");
            assertThat(first.state()).isEqualTo(expired ? BuyerCheckoutState.FAILED : BuyerCheckoutState.PAID);
            assertThat(captureRequestCount() - before).isEqualTo(expired ? 0 : 1);
            assertThat(providerCalls()).containsEntry("POST /v2/checkout/orders/" + token + "/authorize", 1);
            assertThat(workflowStates(checkoutId)).isEqualTo(expired ? "CANCELLED" : "CLAIMED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_journal WHERE checkout_id = ?",
                    Integer.class, checkoutId)).isEqualTo(expired ? 0 : 1);
            assertThat(localReservations(fixture)).isZero();
        }
    }

    @Test
    void expiredRemoteReservationVoidsAuthorizationInsteadOfCapturing() throws Exception {
        Fixture fixture = fixture("remote-claim-expired");
        UUID reservationId = UUID.randomUUID();
        INVENTORY.enqueue(reserved(reservationId));
        CheckoutResponse reserved = checkout(fixture.buyer());
        takeCommand(5, TimeUnit.SECONDS);
        int capturesBefore = captureRequestCount();
        INVENTORY.enqueue(conflict("RESERVATION_EXPIRED"));
        INVENTORY.enqueue(cancelled(reservationId));

        CheckoutResponse failed = payAndApprove(reserved.checkoutId());

        assertThat(failed.state()).isEqualTo(BuyerCheckoutState.FAILED);
        assertThat(captureRequestCount() - capturesBefore).isZero();
        assertThat(workflowStates(reserved.checkoutId())).isEqualTo("CANCELLED");
        assertThat(takeCommand(5, TimeUnit.SECONDS).getPath()).endsWith("/claim");
        assertThat(takeCommand(5, TimeUnit.SECONDS).getPath()).endsWith("/reservations/cancel");
    }

    @Test
    void unknownClaimKeepsAuthorizationUntilReconcileClaimsAndCapturesOnce() throws Exception {
        Fixture fixture = fixture("remote-claim-unknown");
        UUID reservationId = UUID.randomUUID();
        INVENTORY.enqueue(reserved(reservationId));
        CheckoutResponse reserved = checkout(fixture.buyer());
        takeCommand(5, TimeUnit.SECONDS);
        int capturesBefore = captureRequestCount();
        INVENTORY.enqueue(new MockResponse().setResponseCode(503));

        CheckoutResponse pending = payAndApprove(reserved.checkoutId());

        assertThat(pending.state()).isEqualTo(BuyerCheckoutState.PAYMENT_PENDING);
        assertThat(captureRequestCount() - capturesBefore).isZero();
        INVENTORY.enqueue(transitioned(reservationId, "CLAIMED"));

        CheckoutResponse paid = checkoutPayments.reconcile(reserved.checkoutId(), "claim-retry-" + UUID.randomUUID());
        CheckoutResponse replayed = checkoutPayments.reconcile(reserved.checkoutId(), "claim-replay-" + UUID.randomUUID());

        assertThat(paid.state()).isEqualTo(BuyerCheckoutState.PAID);
        assertThat(replayed.state()).isEqualTo(BuyerCheckoutState.PAID);
        assertThat(captureRequestCount() - capturesBefore).isEqualTo(1);
        assertThat(takeCommand(5, TimeUnit.SECONDS).getPath()).endsWith("/claim");
        assertThat(takeCommand(5, TimeUnit.SECONDS).getPath()).endsWith("/claim");
        assertThat(takeCommand(200, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void unknownCaptureAfterClaimKeepsClaimedStockWithoutReleasingIt() throws Exception {
        Fixture fixture = fixture("remote-capture-unknown");
        UUID reservationId = UUID.randomUUID();
        INVENTORY.enqueue(reserved(reservationId));
        CheckoutResponse reserved = checkout(fixture.buyer());
        takeCommand(5, TimeUnit.SECONDS);
        INVENTORY.enqueue(transitioned(reservationId, "CLAIMED"));
        // PayPal adapter는 COMPLETED/PENDING 외 capture 응답을 결과 미확정으로 취급한다.
        queueCaptureStatus("DECLINED");

        CheckoutResponse unknown = payAndApprove(reserved.checkoutId());

        assertThat(unknown.state()).isEqualTo(BuyerCheckoutState.PAYMENT_UNKNOWN);
        assertThat(workflowStates(reserved.checkoutId())).isEqualTo("CLAIMED");
        assertThat(takeCommand(5, TimeUnit.SECONDS).getPath()).endsWith("/claim");
        // 매입 결과가 불확실한 동안 판매 확정 재고를 되돌리면 이중 판매가 생길 수 있으므로 원격 호출을 추가하지 않는다.
        assertThat(takeCommand(200, TimeUnit.MILLISECONDS)).isNull();
    }

    /**
     * 원격 claim 호출이 진행 중(lease 보유)일 때 도착한 구매자 취소는 그 자리에서 적용되지 않는다. 저장소가 진행 중인
     * claim 의 lease 를 빼앗지 않기 때문이다. 취소가 사라지지 않고 복구 경로가 이어받는지 확인한다: 체크아웃은
     * {@code CANCEL_PENDING} 으로 남고, claim 이 끝나 lease 가 풀린 뒤 {@code finalizeDue} 가 취소를 다시 보내
     * 원격 예약을 취소하고 체크아웃을 {@code CANCELLED} 로 닫는다. 이 이어받기가 없으면 claim 이 이긴 재고가 취소된
     * 주문 뒤에 남는다.
     */
    @Test
    void claimCompensationWaitsForActiveClaimLeaseThenRefundsAfterCancel() throws Exception {
        PaidRemoteOrder paid = paidRemoteOrder("remote-claim-lease-compensation");
        UUID checkoutId = jdbc.queryForObject(
                "SELECT checkout_id FROM purchase_order WHERE order_id = ?", UUID.class, paid.orderId());
        UUID workflowId = jdbc.queryForObject(
                "SELECT reservation_workflow_id FROM purchase_order WHERE order_id = ?", UUID.class, paid.orderId());
        jdbc.update("UPDATE buyer_checkout SET state = 'INVENTORY_CLAIM_PENDING' WHERE checkout_id = ?", checkoutId);
        jdbc.update("UPDATE purchase_order SET state = 'INVENTORY_CLAIM_PENDING' WHERE order_id = ?", paid.orderId());
        jdbc.update("""
                UPDATE order_inventory_reservation_workflow
                SET workflow_state = 'RESERVED', lease_token = ?, lease_until = now() + interval '5 minutes'
                WHERE workflow_id = ?
                """, UUID.randomUUID(), workflowId);
        jdbc.update("""
                UPDATE order_inventory_location_command SET command_state = 'RESERVED' WHERE workflow_id = ?
                """, workflowId);
        String key = "claim-rejected:" + checkoutId;

        finalizer.finalizeDue(100);

        assertThat(checkoutState(checkoutId)).isEqualTo("INVENTORY_CLAIM_PENDING");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM order_refund_request WHERE idempotency_key = ?",
                Integer.class, key)).isZero();

        jdbc.update("""
                UPDATE order_inventory_reservation_workflow SET lease_token = NULL, lease_until = NULL
                WHERE workflow_id = ?
                """, workflowId);
        INVENTORY.enqueue(cancelled(paid.reservationId()));
        coordinator.cancel(workflowId);
        finalizer.finalizeDue(100);

        assertThat(checkoutState(checkoutId)).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM order_refund_request WHERE idempotency_key = ?",
                Integer.class, key)).isEqualTo(1);
    }

    @Test
    void capturedCheckoutWithRejectedClaimRefundsAndReversesSettlementWithoutRestock() throws Exception {
        PaidRemoteOrder paid = paidRemoteOrder("remote-claim-compensation");
        UUID checkoutId = jdbc.queryForObject(
                "SELECT checkout_id FROM purchase_order WHERE order_id = ?", UUID.class, paid.orderId());
        jdbc.update("UPDATE buyer_checkout SET state = 'INVENTORY_CLAIM_PENDING' WHERE checkout_id = ?", checkoutId);
        jdbc.update("UPDATE purchase_order SET state = 'INVENTORY_CLAIM_PENDING' WHERE order_id = ?", paid.orderId());
        jdbc.update("""
                UPDATE order_inventory_reservation_workflow
                SET workflow_state = 'CANCELLED', lease_token = NULL, lease_until = NULL
                WHERE workflow_id = (SELECT reservation_workflow_id FROM purchase_order WHERE order_id = ?)
                """, paid.orderId());
        jdbc.update("""
                UPDATE order_inventory_location_command
                SET command_state = 'RELEASED'
                WHERE workflow_id = (SELECT reservation_workflow_id FROM purchase_order WHERE order_id = ?)
                """, paid.orderId());
        String key = "claim-rejected:" + checkoutId;
        assertThat(finalizer.pendingClaimCompensations(100))
                .anyMatch(item -> item.checkoutId().equals(checkoutId) && item.refundStatus().equals("NOT_STARTED"));

        finalizer.finalizeDue(100);

        assertThat(checkoutState(checkoutId)).isEqualTo("FAILED");
        assertThat(orderStates(checkoutId)).isEqualTo("FAILED");
        assertThat(workflowStates(checkoutId)).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM order_refund_request WHERE idempotency_key = ?",
                Integer.class, key)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT payment_refund_status FROM order_refund_request WHERE idempotency_key = ?",
                String.class, key)).isEqualTo("COMPLETED");
        UUID refundId = jdbc.queryForObject(
                "SELECT refund_id FROM order_refund_request WHERE idempotency_key = ?", UUID.class, key);
        assertThat(restockStates(refundId)).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_journal WHERE source_refund_id = ?",
                Integer.class, refundId)).isEqualTo(1);
        assertThat(localReservations(new Fixture(paid.sellerId(), LOCATIONS[0], paid.sku(), paid.buyerRef()))).isZero();

        finalizer.finalizeDue(100);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM order_refund_request WHERE idempotency_key = ?",
                Integer.class, key)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_journal WHERE source_refund_id = ?",
                Integer.class, refundId)).isEqualTo(1);
    }

    @Test
    void claimCompensationReplayRejectsChangedItemFacts() throws Exception {
        PaidRemoteOrder paid = paidRemoteOrder("remote-claim-item-fingerprint");
        UUID checkoutId = jdbc.queryForObject(
                "SELECT checkout_id FROM purchase_order WHERE order_id = ?", UUID.class, paid.orderId());
        jdbc.update("UPDATE buyer_checkout SET state = 'INVENTORY_CLAIM_PENDING' WHERE checkout_id = ?", checkoutId);
        jdbc.update("UPDATE purchase_order SET state = 'INVENTORY_CLAIM_PENDING' WHERE order_id = ?", paid.orderId());
        jdbc.update("""
                UPDATE order_inventory_reservation_workflow
                SET workflow_state = 'CANCELLED', lease_token = NULL, lease_until = NULL
                WHERE workflow_id = (SELECT reservation_workflow_id FROM purchase_order WHERE order_id = ?)
                """, paid.orderId());
        jdbc.update("""
                UPDATE order_inventory_location_command
                SET command_state = 'RELEASED'
                WHERE workflow_id = (SELECT reservation_workflow_id FROM purchase_order WHERE order_id = ?)
                """, paid.orderId());

        assertThat(refunds.prepareClaimRejectedRefunds(checkoutId)).hasSize(1);
        UUID refundId = jdbc.queryForObject("""
                SELECT refund_id FROM order_refund_request WHERE idempotency_key = ?
                """, UUID.class, "claim-rejected:" + checkoutId);
        jdbc.update("""
                UPDATE order_refund_request_item SET quantity = quantity + 1 WHERE refund_id = ?
                """, refundId);

        assertThatThrownBy(() -> refunds.prepareClaimRejectedRefunds(checkoutId))
                .hasMessageContaining("Claim-rejected refund facts changed");
    }

    @Test
    void cancelArrivingDuringAnInFlightClaimIsAppliedByRecoveryOnceTheClaimLeaseEnds() throws Exception {
        Fixture fixture = fixture("remote-cancel-during-claim");
        UUID reservationId = UUID.randomUUID();
        INVENTORY.enqueue(reserved(reservationId));
        CheckoutResponse reserved = checkout(fixture.buyer());
        takeCommand(5, TimeUnit.SECONDS);
        UUID workflowId = jdbc.queryForObject(
                "SELECT reservation_workflow_id FROM purchase_order WHERE checkout_id = ?", UUID.class,
                reserved.checkoutId());
        // 원격 claim 호출 중인 상황: 다른 worker 가 lease 를 쥐고 있다.
        jdbc.update("""
                UPDATE order_inventory_reservation_workflow
                SET lease_token = ?, lease_until = now() + interval '60 seconds'
                WHERE workflow_id = ?
                """, UUID.randomUUID(), workflowId);

        checkoutPayments.cancel(reserved.checkoutId(), "cancel-during-claim-" + UUID.randomUUID());

        assertThat(checkoutState(reserved.checkoutId())).isEqualTo("CANCEL_PENDING");
        assertThat(workflowStates(reserved.checkoutId())).isEqualTo("RESERVED");
        assertThat(takeCommand(200, TimeUnit.MILLISECONDS))
                .as("진행 중인 claim 의 lease 를 빼앗지 않고 원격 호출도 하지 않는다").isNull();

        // claim 이 기록되며 lease 가 풀린다. 이제 복구 경로가 취소를 다시 보낼 수 있다.
        jdbc.update("""
                UPDATE order_inventory_reservation_workflow SET lease_token = NULL, lease_until = NULL
                WHERE workflow_id = ?
                """, workflowId);
        INVENTORY.enqueue(cancelled(reservationId));
        finalizer.finalizeDue(10);

        assertThat(workflowStates(reserved.checkoutId())).isEqualTo("CANCELLED");
        assertThat(checkoutState(reserved.checkoutId())).isEqualTo("CANCELLED");
        assertThat(orderStates(reserved.checkoutId())).isEqualTo("CANCELLED");
        assertThat(takeCommand(5, TimeUnit.SECONDS).getPath()).endsWith("/cancel");
    }

    @Test
    void cancellingClaimedWorkflowRestoresRemoteStock() throws Exception {
        Fixture fixture = fixture("remote-claimed-cancel");
        UUID reservationId = UUID.randomUUID();
        INVENTORY.enqueue(reserved(reservationId));
        CheckoutResponse reserved = checkout(fixture.buyer());
        takeCommand(5, TimeUnit.SECONDS);
        UUID workflowId = jdbc.queryForObject(
                "SELECT reservation_workflow_id FROM purchase_order WHERE checkout_id = ?", UUID.class,
                reserved.checkoutId());
        INVENTORY.enqueue(transitioned(reservationId, "CLAIMED"));
        assertThat(coordinator.claim(workflowId)).isEqualTo(LocationReservationService.ClaimOutcome.CLAIMED);
        assertThat(coordinator.claim(workflowId)).isEqualTo(LocationReservationService.ClaimOutcome.CLAIMED);
        INVENTORY.enqueue(transitioned(reservationId, "RELEASED"));

        assertThat(coordinator.cancel(workflowId).status()).isEqualTo(LocationReservationWorkflowState.CANCELLED);

        assertThat(takeCommand(5, TimeUnit.SECONDS).getPath()).endsWith("/claim");
        assertThat(takeCommand(5, TimeUnit.SECONDS).getPath())
                .endsWith("/reservations/" + reservationId + "/restore");
        assertThat(takeCommand(200, TimeUnit.MILLISECONDS)).isNull();
    }



    @Test
    void inspectedReturnRestocksAtItsSourceShipmentReservation() throws Exception {
        PaidRemoteOrder paid = paidRemoteOrder("remote-return-restock");
        fulfillments.start(paid.sellerId(), paid.orderId());
        var shipment = shipments.create(new OrderRequest.Shipment(paid.sellerId(), paid.orderId(),
                "return-shipment-" + UUID.randomUUID(), null, null,
                List.of(new OrderRequest.Shipment.Item(paid.orderItemId(), 1))));
        shipments.deliver(paid.sellerId(), paid.orderId(), shipment.shipmentId());

        var requested = returns.request(new OrderRequest.Return(paid.buyerRef(), paid.orderId(),
                "return-request-" + UUID.randomUUID(),
                List.of(new OrderRequest.Return.Item(paid.orderItemId(), 1, shipment.shipmentId())), null, null));
        returns.receive(paid.sellerId(), paid.orderId(), requested.returnId());
        INVENTORY.enqueue(transitioned(paid.reservationId(), "CLAIMED"));
        var inspected = returns.inspect(paid.sellerId(), paid.orderId(), requested.returnId(),
                new OrderRequest.ReturnInspection(List.of(new OrderRequest.ReturnInspection.Item(
                        paid.orderItemId(), OrderRequest.ReturnInspection.Result.PASSED))));

        assertThat(inspected.status().name()).isEqualTo("REFUND_RECORDED");
        RecordedRequest restock = takeCommand(5, TimeUnit.SECONDS);
        assertThat(restock.getPath()).endsWith("/reservations/" + paid.reservationId() + "/restock");
        assertThat(restockStates(inspected.items().getFirst().refundId())).isEqualTo("COMPLETED");
    }

    private PaidRemoteOrder paidRemoteOrder(String label) throws Exception {
        Fixture fixture = fixture(label);
        UUID reservationId = UUID.randomUUID();
        INVENTORY.enqueue(reserved(reservationId));
        CheckoutResponse reserved = checkout(fixture.buyer());
        INVENTORY.enqueue(transitioned(reservationId, "CLAIMED"));
        CheckoutResponse paid = payAndApprove(reserved.checkoutId());
        assertThat(paid.state()).isEqualTo(BuyerCheckoutState.PAID);
        takeCommand(5, TimeUnit.SECONDS);
        takeCommand(5, TimeUnit.SECONDS);
        UUID orderId = paid.orders().getFirst().orderId();
        UUID orderItemId = jdbc.queryForObject("SELECT order_item_id FROM order_item WHERE order_id = ?", UUID.class, orderId);
        return new PaidRemoteOrder(fixture.sellerId(), orderId, orderItemId, reservationId, fixture.sku(),
                fixture.buyer());
    }

    private void makeRestockDue(UUID refundId) {
        jdbc.update("UPDATE order_inventory_restock SET next_attempt_at = now() - interval '1 second' "
                + "WHERE refund_id = ?", refundId);
    }

    private String restockStates(UUID refundId) {
        return jdbc.queryForObject(
                "SELECT string_agg(DISTINCT restock_state, ',') FROM order_inventory_restock WHERE refund_id = ?",
                String.class, refundId);
    }

    private record PaidRemoteOrder(UUID sellerId, UUID orderId, UUID orderItemId, UUID reservationId, String sku,
                                  String buyerRef) {
    }

    private CheckoutResponse payAndApprove(UUID checkoutId) throws Exception {
        CheckoutResponse paymentPending = mapper.readValue(mockMvc.perform(
                        post("/api/checkouts/{checkoutId}/payment", checkoutId))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), CheckoutResponse.class);
        String providerOrderId = paymentPending.paymentApprovalUrl()
                .substring(paymentPending.paymentApprovalUrl().lastIndexOf('/') + 1);
        return mapper.readValue(mockMvc.perform(
                        get("/api/checkouts/{checkoutId}/payment/return", checkoutId).param("token", providerOrderId))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), CheckoutResponse.class);
    }

    private Fixture fixture(String label) throws Exception {
        UUID sellerId = sellers.createSeller().sellerId();
        UUID locationId = LOCATIONS[nextLocation++];
        CatalogResponse.Product product = products.createProduct(sellerId,
                new ProductRequest.CreateProduct(label + "-" + UUID.randomUUID(), null));
        String sku = label + "-" + UUID.randomUUID();
        products.registerSku(sellerId, product.productId(), new ProductRequest.RegisterSellerSku(sku, 100, 0));
        jdbc.update("INSERT INTO inventory_location(location_id,seller_id,location_code,name,priority,active)"
                + " VALUES (?,?,?,?,0,TRUE)", locationId, sellerId, "REMOTE-" + UUID.randomUUID(), label);
        // 로컬 재고는 location 선택 근거로만 쓰이며, 원격 예약 경로에서는 차감되지 않아야 한다.
        adjustments.adjust(sellerId, sku, locationId, "seed-" + UUID.randomUUID(), 2, "seed");
        String buyer = label + "-buyer-" + UUID.randomUUID();
        mockMvc.perform(put("/api/buyers/{buyer}/cart/items/{sellerId}/{sku}", buyer, sellerId, sku)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"quantity\":1}"))
                .andExpect(status().isOk());
        return new Fixture(sellerId, locationId, sku, buyer);
    }

    private CheckoutResponse checkout(String buyer) throws Exception {
        return mapper.readValue(mockMvc.perform(post("/api/buyers/{buyer}/cart/checkout", buyer)
                        .header("Idempotency-Key", "remote-checkout-" + UUID.randomUUID()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), CheckoutResponse.class);
    }

    private String checkoutState(UUID checkoutId) {
        return jdbc.queryForObject("SELECT state FROM buyer_checkout WHERE checkout_id=?", String.class, checkoutId);
    }

    private String orderStates(UUID checkoutId) {
        return jdbc.queryForObject("SELECT string_agg(DISTINCT state, ',') FROM purchase_order WHERE checkout_id=?",
                String.class, checkoutId);
    }

    private String workflowStates(UUID checkoutId) {
        return jdbc.queryForObject("""
                SELECT string_agg(DISTINCT workflow.workflow_state, ',')
                FROM purchase_order purchase
                JOIN order_inventory_reservation_workflow workflow
                  ON workflow.workflow_id = purchase.reservation_workflow_id
                WHERE purchase.checkout_id = ?
                """, String.class, checkoutId);
    }

    private void makeWorkflowsDue(UUID checkoutId) {
        jdbc.update("""
                UPDATE order_inventory_reservation_workflow
                SET next_attempt_at = now() - interval '1 second'
                WHERE workflow_id IN (SELECT reservation_workflow_id FROM purchase_order WHERE checkout_id = ?)
                """, checkoutId);
    }

    private int localReservations(Fixture fixture) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM inventory_reservation WHERE seller_id=? AND sku_id=?",
                Integer.class, fixture.sellerId(), fixture.sku());
    }

    private int cartItemCount(String buyer) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM shopping_cart_item i JOIN shopping_cart c ON c.cart_id=i.cart_id WHERE c.buyer_ref=?",
                Integer.class, buyer);
    }

    private static MockWebServer startServer() {
        MockWebServer server = new MockWebServer();
        try {
            server.start();
            return server;
        } catch (IOException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static String endpointConfiguration() {
        String baseUrl = INVENTORY.url("/").toString().replaceAll("/$", "");
        StringBuilder endpoints = new StringBuilder();
        for (UUID location : LOCATIONS) {
            if (!endpoints.isEmpty()) endpoints.append(';');
            endpoints.append(location).append('=').append(baseUrl);
        }
        return endpoints.toString();
    }

    private static MockResponse reserved(UUID reservationId) {
        return reserved(reservationId, Instant.now().plusSeconds(120));
    }

    private static MockResponse reserved(UUID reservationId, Instant expiresAt) {
        return new MockResponse().setResponseCode(201)
                .addHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .setBody("{\"reservationId\":\"" + reservationId + "\",\"status\":\"RESERVED\","
                        + "\"expiresAt\":\"" + expiresAt + "\"}");
    }

    private static MockResponse cancelled(UUID reservationId) {
        return new MockResponse().setResponseCode(200)
                .addHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .setBody("{\"reservationId\":\"" + reservationId + "\",\"status\":\"CANCELLED\"}");
    }

    private static MockResponse transitioned(UUID reservationId, String status) {
        return new MockResponse().setResponseCode(200)
                .addHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .setBody("{\"reservationId\":\"" + reservationId + "\",\"status\":\"" + status + "\","
                        + "\"expiresAt\":\"" + Instant.now().plusSeconds(60) + "\"}");
    }

    private static MockResponse conflict(String code) {
        return new MockResponse().setResponseCode(409)
                .addHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                .setBody("{\"code\":\"" + code + "\",\"message\":\"rejected\"}");
    }

    /** routing용 재고 조회(GET stock)를 건너뛰고 다음 원격 명령 요청을 반환한다. */
    private static RecordedRequest takeCommand(long timeout, TimeUnit unit) throws InterruptedException {
        while (true) {
            RecordedRequest request = INVENTORY.takeRequest(timeout, unit);
            if (request == null || !"GET".equals(request.getMethod()) || !request.getPath().contains("/availability/")) {
                return request;
            }
        }
    }

    /**
     * checkout 전 location routing을 위한 원격 재고 조회(GET stock)는 충분한 재고로 답하고,
     * 예약·claim·취소 등 명령 응답은 테스트가 넣은 순서대로 돌려준다.
     */
    private static volatile int availabilityStatus = 200;
    private static volatile int availableQuantity = 100;

    private static final class StockAwareDispatcher extends QueueDispatcher {
        @Override
        public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
            if ("GET".equals(request.getMethod()) && request.getPath() != null && request.getPath().contains("/availability/")) {
                if (availabilityStatus != 200) {
                    return new MockResponse().setResponseCode(availabilityStatus);
                }
                return new MockResponse().setResponseCode(200)
                        .addHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE)
                        .setBody("{\"available\":" + availableQuantity + "}");
            }
            return super.dispatch(request);
        }
    }

    private static final class CleanupDispatcher extends Dispatcher {
        @Override
        public MockResponse dispatch(RecordedRequest request) {
            return new MockResponse().setResponseCode(503);
        }
    }

    private record Fixture(UUID sellerId, UUID locationId, String sku, String buyer) {
    }
}

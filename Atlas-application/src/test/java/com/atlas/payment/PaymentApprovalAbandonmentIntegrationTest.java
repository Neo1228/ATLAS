package com.atlas.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.inventory.dto.response.InventoryResponse;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.application.service.PaymentRecoveryScheduler;
import com.atlas.order.service.CartService;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.inventory.service.InventoryService;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.model.BuyerCheckoutState;
import com.atlas.order.model.OrderState;
import com.atlas.order.service.CartCheckoutService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.order.service.OrderService;
import com.atlas.payment.dto.response.PaymentResponse;
import com.atlas.payment.model.PaymentRecoveryJobStatus;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.service.PaymentRecoveryService;
import com.atlas.payment.service.PaymentService;
import com.atlas.support.AppendOnlyTestReset;
import com.atlas.support.SharedPostgresContainer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 구매자가 PayPal 승인 화면에서 이탈한 경우를 재현한다. 콜백은 오지 않고, worker만 남는다.
 *
 * <p>기대 동작: 승인 deadline이 지나면 worker가 provider에 실제 상태를 확인하고, 아직 승인 전이면
 * 결제를 닫아 재고 예약을 해제한다. capture가 이미 확정된 경우에는 재고를 해제하지 않고 정상
 * 결제로 수렴한다.
 *
 * <p>PayPal 이 확정적으로 거절한 주문 생성·capture 는 한 번의 호출 뒤 종결하고 재고를 돌려주는지도 같은 worker 로 본다.
 */
@Testcontainers
@SpringBootTest
class PaymentApprovalAbandonmentIntegrationTest extends PayPalIntegrationTestSupport {
    private static final String CREATE_ORDER_CALL = "POST /v2/checkout/orders";

    @Container
    private static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create()
            .withDatabaseName("atlas");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        paypalTestProperties(properties);
        properties.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.payment.paypal.webhook-retry.worker.enabled", () -> "false");
        properties.add("atlas.payment.recovery.worker.enabled", () -> "false");
        properties.add("atlas.payment.recovery.initial-delay", () -> "PT0S");
        properties.add("atlas.payment.approval-ttl", () -> "PT30M");
    }

    @Autowired private PaymentService payments;
    @Autowired private PaymentRecoveryService recovery;
    @Autowired private OrderService orders;
    @Autowired private CheckoutPaymentService checkouts;
    @Autowired private OrderRefundService refunds;
    @Autowired private CartCheckoutService cartCheckouts;
    @Autowired private CartService carts;
    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private InventoryService inventory;
    @Autowired private JdbcTemplate jdbc;

    private PaymentRecoveryScheduler worker;
    private PaymentRecoveryScheduler fastWorker;

    @BeforeEach
    void setUp() {
        AppendOnlyTestReset.clear(jdbc, "payment_recovery_operator_action");
        jdbc.update("DELETE FROM payment_recovery_job");
        worker = new PaymentRecoveryScheduler(
                recovery, payments, orders, checkouts, refunds, new SimpleMeterRegistry(), 10,
                Duration.ofSeconds(60), 8, 8, Duration.ofHours(24), Duration.ofSeconds(1),
                Duration.ofMinutes(15));
        // 재시도 간격만 줄인 실제 worker. 최대 시도 8회, 24시간 window 는 운영 값 그대로다.
        fastWorker = new PaymentRecoveryScheduler(recovery, payments, orders, checkouts, refunds,
                new SimpleMeterRegistry(), 10, Duration.ofSeconds(60), 8, 8, Duration.ofHours(24),
                Duration.ofMillis(1), Duration.ofMillis(5));
    }

    @Test
    void abandonedApprovalClosesPaymentAndReleasesInventoryAfterTheDeadline() {
        Fixture fixture = awaitingApproval();
        assertThat(job(fixture.attemptId()))
                .containsEntry("status", PaymentRecoveryJobStatus.WAITING_FOR_BUYER.name());
        assertThat(inventory.find(fixture.sellerId(), fixture.skuId()).reserved()).isEqualTo(1);

        expireDeadline(fixture.attemptId());
        // 구매자는 아무 신호도 보내지 않는다. worker만 반복 실행된다. provider 조회 결과도
        // 여전히 payer 승인 대기다.
        providerStillAwaitsPayer();
        pollUntilDone();

        assertThat(payments.findCheckout(fixture.checkoutId()).state()).isEqualTo(PaymentState.VOIDED);
        assertThat(jdbc.queryForObject(
                "SELECT state FROM buyer_checkout WHERE checkout_id = ?",
                String.class, fixture.checkoutId())).isEqualTo(BuyerCheckoutState.FAILED.name());
        assertThat(jdbc.queryForObject(
                "SELECT state FROM purchase_order WHERE order_id = ?",
                String.class, fixture.orderId())).isEqualTo(OrderState.FAILED.name());
        InventoryResponse.Pool pool = inventory.find(fixture.sellerId(), fixture.skuId());
        assertThat(pool.available()).isEqualTo(1);
        assertThat(pool.reserved()).isZero();
        assertThat(pool.claimed()).isZero();
        assertThat(job(fixture.attemptId()))
                .containsEntry("status", PaymentRecoveryJobStatus.COMPLETED.name());
    }

    @Test
    void lateApprovalAfterTheDeadlineStillConvergesToCaptureWithoutReleasingInventory() {
        Fixture fixture = awaitingApproval();
        expireDeadline(fixture.attemptId());

        // deadline 경과 후 구매자가 승인하고 PayPal이 실제로 capture까지 완료한 경우.
        // provider 조회가 승인 상태를 돌려주므로, 결제를 닫아버리면 자금 이동을 놓친다.
        queueOrderStatus("APPROVED");
        queueOrderAuthorizationStatus("NONE"); // 첫 승인 전 GET에 가짜 승인 ID를 넣지 않는다.
        pollUntilDone();

        assertThat(captureRequestCount()).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT state FROM buyer_checkout WHERE checkout_id = ?",
                String.class, fixture.checkoutId())).isEqualTo(BuyerCheckoutState.PAID.name());
        assertThat(jdbc.queryForObject(
                "SELECT state FROM purchase_order WHERE order_id = ?",
                String.class, fixture.orderId())).isEqualTo(OrderState.PAID.name());
        InventoryResponse.Pool pool = inventory.find(fixture.sellerId(), fixture.skuId());
        assertThat(pool.claimed()).isEqualTo(1);
        assertThat(pool.reserved()).isZero();
        assertThat(settlementJournalCount(fixture.checkoutId())).isEqualTo(1);
    }

    @Test
    void aParkedApprovalWaitWithoutADeadlineIsStillResumed() {
        Fixture fixture = awaitingApproval();
        assertThat(job(fixture.attemptId()))
                .containsEntry("status", PaymentRecoveryJobStatus.WAITING_FOR_BUYER.name());

        // 과거 데이터나 다른 경로가 deadline 없이 대기 상태를 만들 수 있다. 그런 행은 재개
        // sweep의 조건(deadline 경과)에 걸리지 않아 영원히 남는다. NULL은 즉시 확정 대상이다.
        jdbc.update("UPDATE payment_attempt SET approval_expires_at = NULL WHERE attempt_id = ?",
                fixture.attemptId());
        providerStillAwaitsPayer();
        pollUntilDone();

        assertThat(payments.findCheckout(fixture.checkoutId()).state()).isEqualTo(PaymentState.VOIDED);
        assertThat(jdbc.queryForObject(
                "SELECT state FROM buyer_checkout WHERE checkout_id = ?",
                String.class, fixture.checkoutId())).isEqualTo(BuyerCheckoutState.FAILED.name());
        assertThat(inventory.find(fixture.sellerId(), fixture.skuId()).reserved()).isZero();
        assertThat(job(fixture.attemptId()))
                .containsEntry("status", PaymentRecoveryJobStatus.COMPLETED.name());
    }

    @Test
    void authorizationPendingAfterARealMutationCannotBeClosedAsBuyerInaction() {
        Fixture fixture = awaitingApproval();
        expireDeadline(fixture.attemptId());
        queueOrderStatus("APPROVED");
        queueAuthorizationStatus("PENDING");

        worker.poll();

        PaymentResponse current = payments.findCheckout(fixture.checkoutId());
        assertThat(current.state()).isEqualTo(PaymentState.UNKNOWN);
        assertThat(current.authorizationActive()).isTrue();
        assertThat(providerCalls()).containsEntry("GET /v2/checkout/orders/" + current.providerOrderId(), 1)
                .containsEntry("POST /v2/checkout/orders/" + current.providerOrderId() + "/authorize", 1);
        assertThat(jdbc.queryForObject("SELECT provider_authorization_id FROM payment_attempt WHERE attempt_id = ?",
                String.class, fixture.attemptId())).isNotBlank();
        assertUnsettled(fixture);

        // 같은 승인 ID가 남아 있는 동안 오래된 미승인 응답을 반복해도 작업 예산은 유한하다.
        for (int remaining = 0; remaining < 7; remaining++) {
            makeDue(fixture);
            providerStillAwaitsPayer();
            worker.poll();
        }
        assertThat(job(fixture.attemptId())).containsEntry("status", "NEEDS_REVIEW");
        assertThat(jdbc.queryForObject("SELECT last_error_code FROM payment_recovery_job WHERE payment_attempt_id = ?",
                String.class, fixture.attemptId())).isNotBlank();
        assertUnsettled(fixture);
    }

    @Test
    void interruptedApprovalWithoutTerminalEvidenceExhaustsTheBudgetAndKeepsStock() {
        Fixture fixture = awaitingApproval();
        String providerOrderId = payments.findCheckout(fixture.checkoutId()).providerOrderId();
        expireDeadline(fixture.attemptId());
        jdbc.update("""
                UPDATE payment_attempt SET provider_call_claim_token = ?,
                       provider_call_claim_until = clock_timestamp() - INTERVAL '1 second'
                WHERE attempt_id = ?
                """, UUID.randomUUID(), fixture.attemptId());

        for (int remaining = 0; remaining < 8; remaining++) {
            makeDue(fixture);
            providerStillAwaitsPayer();
            worker.poll();
            assertUnsettled(fixture);
        }

        assertThat(job(fixture.attemptId())).containsEntry("status", PaymentRecoveryJobStatus.NEEDS_REVIEW.name());
        assertThat(payments.findCheckout(fixture.checkoutId()).authorizationActive()).isTrue();
        assertThat(providerCalls())
                .containsKey("GET /v2/checkout/orders/" + providerOrderId)
                .doesNotContainKey("POST /v2/checkout/orders/" + providerOrderId + "/authorize");
    }

    @Test
    void recoveryTakesAnInterruptedCallbackBeforeTheBuyerWindowEnds() {
        Fixture fixture = awaitingApproval();
        jdbc.update("""
                UPDATE payment_attempt SET provider_call_claim_token = ?,
                       provider_call_claim_until = clock_timestamp() - INTERVAL '1 second'
                WHERE attempt_id = ?
                """, UUID.randomUUID(), fixture.attemptId());
        recovery.activateAttemptFromBuyer(fixture.attemptId(), Duration.ZERO);
        queueOrderStatus("APPROVED");
        worker.poll();
        assertThat(payments.findCheckout(fixture.checkoutId()).state()).isEqualTo(PaymentState.CAPTURED);
        assertThat(captureRequestCount()).isEqualTo(1);
        assertThat(settlementJournalCount(fixture.checkoutId())).isEqualTo(1);
    }

    @Test
    void definitivelyRejectedOrderCreationFailsTheOrderOnceAndReleasesInventory() {
        // 거절을 여러 번 넣어 둔다. 분류가 없으면 worker 가 최대 시도 횟수까지 같은 거절을 다시 받는다.
        for (int i = 0; i < 10; i++) queueRejection("create-order", 422, "DECIMALS_NOT_SUPPORTED");
        ReservedCheckout fixture = reservedCheckout();

        checkouts.submit(fixture.checkoutId());
        pollFastWorker();

        UUID attemptId = payments.findCheckout(fixture.checkoutId()).attemptId();
        assertThat(callCount(CREATE_ORDER_CALL)).isEqualTo(1);
        assertThat(payments.findCheckout(fixture.checkoutId()).state()).isEqualTo(PaymentState.DECLINED);
        assertThat(orderState(fixture.orderId())).isEqualTo(OrderState.FAILED.name());
        InventoryResponse.Pool pool = inventory.find(fixture.sellerId(), fixture.skuId());
        assertThat(pool.available()).isEqualTo(1);
        assertThat(pool.reserved()).isZero();
        assertThat(pool.claimed()).isZero();
        assertThat(jobStatus(attemptId)).isEqualTo(PaymentRecoveryJobStatus.COMPLETED.name());
    }

    @Test
    void expiredAuthorizationAtCaptureFailsTheOrderOnceAndReleasesInventory() {
        ReservedCheckout fixture = reservedCheckout();
        checkouts.submit(fixture.checkoutId());
        UUID attemptId = payments.findCheckout(fixture.checkoutId()).attemptId();
        // 구매자가 승인했고 authorize 는 성공하지만, 그 사이 PayPal 이 authorization 을 void·만료한 경우.
        // worker 는 주문 조회(승인됨)로 시작해 authorize 와 capture 를 보내고, capture 거절 뒤 주문을 다시 조회한다.
        jdbc.update("UPDATE payment_attempt SET approval_expires_at = CURRENT_TIMESTAMP - INTERVAL '1 second'"
                + " WHERE attempt_id = ?", attemptId);
        queueOrderStatus("APPROVED");
        queueOrderStatus("COMPLETED");
        queueOrderAuthorizationStatus("NONE"); // 첫 승인 전 GET에 가짜 승인 ID를 넣지 않는다.
        queueOrderAuthorizationStatus("VOIDED");
        queueOrderCaptureStatus("NONE");
        queueOrderCaptureStatus("NONE");
        queueRejection("capture", 422, "AUTHORIZATION_VOIDED");

        pollFastWorker();

        assertThat(callCountMatching("POST /v2/payments/authorizations/.+/capture")).isEqualTo(1);
        assertThat(payments.findCheckout(fixture.checkoutId()).state()).isEqualTo(PaymentState.VOIDED);
        assertThat(orderState(fixture.orderId())).isEqualTo(OrderState.FAILED.name());
        InventoryResponse.Pool pool = inventory.find(fixture.sellerId(), fixture.skuId());
        assertThat(pool.available()).isEqualTo(1);
        assertThat(pool.reserved()).isZero();
        assertThat(pool.claimed()).isZero();
        assertThat(jobStatus(attemptId)).isEqualTo(PaymentRecoveryJobStatus.COMPLETED.name());
    }

    @ParameterizedTest
    @ValueSource(strings = {"AUTHORIZATION_VOIDED", "AUTHORIZATION_EXPIRED"})
    void captureRejectedAsUnusableAuthorizationEndsVoidedOnceAfterOrderCheck(String issue) {
        UUID orderId = authorizedPayment();
        queueRejection("capture", 422, issue);
        // 거절 뒤 provider 가 주문을 조회한다: capture 없이 authorization 만 있는 주문.
        queueOrderStatus("COMPLETED");
        queueOrderAuthorizationStatus("AUTHORIZATION_VOIDED".equals(issue) ? "VOIDED" : "CREATED");
        // 만료 거절은 조회의 만료 시각이 이미 지났을 때만 종결한다(EXP-094).
        queueOrderAuthorizationExpiration("2020-01-01T00:00:00Z");
        queueOrderCaptureStatus("NONE");

        PaymentResponse first = payments.reconcile(orderId, "unusable-" + orderId);
        PaymentResponse second = payments.reconcile(orderId, "unusable-again-" + orderId);

        assertThat(first.state()).isEqualTo(PaymentState.VOIDED);
        assertThat(first.authorizationActive()).isFalse();
        assertThat(second.state()).isEqualTo(PaymentState.VOIDED);
        assertThat(callCountMatching("POST /v2/payments/authorizations/.+/capture")).isEqualTo(1);
    }

    @Test
    void captureRejectedButOrderShowsACaptureEndsCaptured() {
        UUID orderId = authorizedPayment();
        queueRejection("capture", 422, "AUTHORIZATION_VOIDED");
        queueOrderStatus("COMPLETED");

        PaymentResponse result = payments.reconcile(orderId, "raced-" + orderId);

        assertThat(result.state()).isEqualTo(PaymentState.CAPTURED);
    }

    private record ReservedCheckout(UUID sellerId, String skuId, UUID checkoutId, UUID orderId) { }

    /** 재고 1개를 예약한 체크아웃(결제 제출 전)을 만든다. */
    private ReservedCheckout reservedCheckout() {
        UUID sellerId = sellers.createSeller().sellerId();
        var product = products.createProduct(sellerId, new ProductRequest.CreateProduct("Definitive rejection", null));
        String skuId = "definitive-rejection-" + UUID.randomUUID();
        products.registerSku(sellerId, product.productId(), new ProductRequest.RegisterSellerSku(skuId, 17_200, 1));
        String buyerRef = "definitive-rejection-buyer-" + UUID.randomUUID();
        carts.setItemQuantity(sellerId, buyerRef, skuId, 1);
        CheckoutResponse reserved = cartCheckouts.checkout(buyerRef, "definitive-rejection-" + UUID.randomUUID());
        return new ReservedCheckout(sellerId, skuId, reserved.checkoutId(), reserved.orders().getFirst().orderId());
    }

    private String orderState(UUID orderId) {
        return jdbc.queryForObject("SELECT state FROM purchase_order WHERE order_id = ?", String.class, orderId);
    }

    private String jobStatus(UUID attemptId) {
        return jdbc.queryForObject(
                "SELECT status FROM payment_recovery_job WHERE payment_attempt_id = ?", String.class, attemptId);
    }

    /** 대기 시간이 1~5ms 라 한 번 돌리면 due 가 된 job 을 이어서 처리한다. 20회면 최대 시도 8회를 넘긴다. */
    private void pollFastWorker() {
        for (int poll = 0; poll < 20; poll++) {
            fastWorker.poll();
        }
    }

    /** 승인과 authorize 까지 끝나 capture 만 남은 결제 시도(AUTHORIZED)를 만든다. */
    private UUID authorizedPayment() {
        UUID orderId = UUID.randomUUID();
        PaymentResponse pending = payments.submitInitial(orderId, BigDecimal.valueOf(17200));
        PaymentResponse authorized = payments.completeApproval(orderId, pending.providerOrderId());
        assertThat(authorized.state()).isEqualTo(PaymentState.AUTHORIZED);
        return orderId;
    }

    private int callCount(String key) {
        return providerCalls().getOrDefault(key, 0);
    }

    private int callCountMatching(String regex) {
        return providerCalls().entrySet().stream().filter(entry -> entry.getKey().matches(regex))
                .mapToInt(Map.Entry::getValue).sum();
    }

    private void assertUnsettled(Fixture fixture) {
        assertThat(payments.findCheckout(fixture.checkoutId()).state()).isEqualTo(PaymentState.UNKNOWN);
        assertThat(inventory.find(fixture.sellerId(), fixture.skuId()).reserved()).isEqualTo(1);
        assertThat(settlementJournalCount(fixture.checkoutId())).isZero();
        assertThat(captureRequestCount()).isZero();
    }

    private void makeDue(Fixture fixture) {
        jdbc.update("""
                UPDATE payment_recovery_job SET available_at = clock_timestamp() - INTERVAL '1 second'
                WHERE payment_attempt_id = ?
                """, fixture.attemptId());
    }

    private record Fixture(UUID sellerId, String skuId, UUID checkoutId, UUID orderId, UUID attemptId) { }

    private Fixture awaitingApproval() {
        UUID sellerId = sellers.createSeller().sellerId();
        var product = products.createProduct(sellerId, new ProductRequest.CreateProduct("Approval abandonment", null));
        String skuId = "approval-abandon-" + UUID.randomUUID();
        products.registerSku(sellerId, product.productId(), new ProductRequest.RegisterSellerSku(skuId, 17_200, 1));
        String buyerRef = "approval-abandon-buyer-" + UUID.randomUUID();
        carts.setItemQuantity(sellerId, buyerRef, skuId, 1);
        CheckoutResponse reserved = cartCheckouts.checkout(buyerRef, "approval-abandon-" + UUID.randomUUID());

        // 주문 생성 직후 worker는 provider를 호출하지 않고 승인 대기로 넘긴다
        // (approvalUrl이 이미 있으므로 getOrder가 필요 없다). 따라서 여기서는
        // provider 상태 queue를 소비하지 않는다.
        CheckoutResponse pending = checkouts.submit(reserved.checkoutId());
        assertThat(pending.paymentState()).isEqualTo(PaymentState.AUTHORIZATION_PENDING);
        PaymentResponse attempt = payments.findCheckout(reserved.checkoutId());
        assertThat(attempt.approvalExpiresAt()).isNotNull();

        worker.poll();
        return new Fixture(sellerId, skuId, reserved.checkoutId(),
                reserved.orders().getFirst().orderId(), attempt.attemptId());
    }

    /** PayPal order가 아직 payer 승인을 기다리는 상태를 흉내낸다. */
    private void providerStillAwaitsPayer() {
        queueOrderStatus("PAYER_ACTION_REQUIRED");
    }

    private void expireDeadline(UUID attemptId) {
        jdbc.update("""
                UPDATE payment_attempt SET approval_expires_at = CURRENT_TIMESTAMP - INTERVAL '1 second'
                WHERE attempt_id = ?
                """, attemptId);
    }

    private Map<String, Object> job(UUID attemptId) {
        var rows = jdbc.queryForList("""
                SELECT status, work_stage FROM payment_recovery_job WHERE payment_attempt_id = ?
                """, attemptId);
        assertThat(rows).as("recovery job for attempt").hasSize(1);
        return rows.getFirst();
    }

    private int settlementJournalCount(UUID checkoutId) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM settlement_journal WHERE checkout_id = ?
                """, Integer.class, checkoutId);
    }

    private void pollUntilDone() {
        for (int attempt = 0; attempt < 8; attempt++) {
            worker.poll();
        }
    }
}

package com.atlas.settlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.account.service.AccountService;
import com.atlas.application.service.PayPalWebhookService;
import com.atlas.application.service.payout.PayoutDispatchApprovalService;
import com.atlas.application.service.payout.PayoutDispatchScheduler;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.dto.response.OrderViewResponse;
import com.atlas.order.model.OrderState;
import com.atlas.order.service.CartCheckoutService;
import com.atlas.order.service.CartService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.payment.PayPalIntegrationTestSupport;
import com.atlas.payment.dto.request.PaymentWebhookSignatureRequest;
import com.atlas.settlement.dto.response.PayoutResponse;
import com.atlas.settlement.exception.SettlementException;
import com.atlas.settlement.model.PayoutDispatchRecord;
import com.atlas.settlement.model.PayoutDispatchState;
import com.atlas.settlement.model.SettlementPayoutState;
import com.atlas.settlement.service.PayoutDispatchStore;
import com.atlas.settlement.service.SettlementPayoutService;
import com.atlas.support.SharedPostgresContainer;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 보류(분쟁 {@code OPEN_DISPUTE}, 계정 정지 {@code SELLER_ACCOUNT_DISABLED})가 송금 시도 한도를 쓰지 않아, 보류가 길어져도
 * 풀린 뒤 운영자 조치 없이 한 번만 송금되는지 PostgreSQL과 실제 worker로 확인한다(ADR-0118).
 *
 * <p>worker의 예약 실행은 하루 뒤로 미루고 {@code dispatchDue()}를 직접 부른다. 다음 확인 시각까지 기다리는 대신
 * {@code available_at}을 지금으로 당겨 시간이 흐른 것을 흉내 낸다.
 */
@Testcontainers
@SpringBootTest
@DirtiesContext
class HeldPayoutReleaseIntegrationTest extends PayPalIntegrationTestSupport {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create()
            .withDatabaseName("atlas")
            .withUsername("atlas")
            .withPassword("atlas");

    /** 기본 시도 한도 8을 넘기는 worker 확인 횟수. */
    private static final int POLLS_WHILE_HELD = 12;
    private static final PaymentWebhookSignatureRequest SIGNATURE = new PaymentWebhookSignatureRequest(
            "SHA256withRSA", "https://local.test/cert", "tx-held-payout", "signature-local",
            "2026-11-30T00:00:00Z");
    private static final AtomicInteger PAYOUT_CREATES = new AtomicInteger();
    /** 참이면 PayPal 생성 요청이 결과를 모르는 500으로 끝난다. 요청은 PayPal에 닿은 것으로 센다. */
    private static final AtomicBoolean CREATE_FAILS = new AtomicBoolean();
    private static final AtomicReference<String> LAST_CREATE_BODY = new AtomicReference<>();
    private static Dispatcher originalDispatcher;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        registry.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
        registry.add("atlas.payment.recovery.worker.enabled", () -> "false");
        registry.add("atlas.payment.paypal.payouts.enabled", () -> "true");
        registry.add("atlas.payment.paypal.payouts.recipient-encryption-key",
                () -> Base64.getEncoder().encodeToString(new byte[32]));
        registry.add("atlas.payment.paypal.payouts.worker.enabled", () -> "true");
        registry.add("atlas.payment.paypal.payouts.worker.initial-delay", () -> "PT24H");
        registry.add("atlas.payment.paypal.payouts.worker.poll-interval", () -> "PT24H");
    }

    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private CartService carts;
    @Autowired private CartCheckoutService checkouts;
    @Autowired private CheckoutPaymentService checkoutPayments;
    @Autowired private PayPalWebhookService webhooks;
    @Autowired private AccountService accounts;
    @Autowired private SettlementPayoutService payouts;
    @Autowired private PayoutDispatchApprovalService approvals;
    @Autowired private PayoutDispatchStore dispatches;
    @Autowired private PayoutDispatchScheduler worker;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void installPayoutsStub() {
        synchronized (HeldPayoutReleaseIntegrationTest.class) {
            if (originalDispatcher == null) {
                originalDispatcher = PAYPAL.getDispatcher();
                PAYPAL.setDispatcher(new Dispatcher() {
                    @Override
                    public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                        String path = request.getPath() == null ? "" : request.getPath().split("\\?", 2)[0];
                        if (path.equals("/v1/payments/payouts") && "POST".equals(request.getMethod())) {
                            if (CREATE_FAILS.get()) {
                                PAYOUT_CREATES.incrementAndGet();
                                return new MockResponse().setResponseCode(500);
                            }
                            return createdBatch(request.getBody().clone().readUtf8());
                        }
                        return originalDispatcher.dispatch(request);
                    }
                });
            }
        }
        PAYOUT_CREATES.set(0);
        CREATE_FAILS.set(false);
    }

    @AfterAll
    static void restoreDispatcher() {
        synchronized (HeldPayoutReleaseIntegrationTest.class) {
            if (originalDispatcher != null) {
                PAYPAL.setDispatcher(originalDispatcher);
                originalDispatcher = null;
            }
        }
    }

    /** 분쟁이 시도 한도보다 오래 이어져도, 판매자 승소 뒤 운영자 requeue 없이 한 번 송금된다(PR #758 관측). */
    @Test
    void disputeHeldPayoutIsSentOnceAfterTheSellerWinsWithoutOperatorAction() {
        Seller seller = sellerWithPaidOrder();
        String disputeId = "PP-D-" + UUID.randomUUID();
        webhooks.handle(SIGNATURE, disputeEvent("CUSTOMER.DISPUTE.CREATED", disputeId, "OPEN", seller, null));
        UUID payoutId = approvedPayoutOfEverything(seller);

        pollWhileHeld(payoutId, "OPEN_DISPUTE");
        webhooks.handle(SIGNATURE, disputeEvent("CUSTOMER.DISPUTE.RESOLVED", disputeId, "RESOLVED", seller,
                "RESOLVED_SELLER_FAVOUR"));

        assertSentExactlyOnce(payoutId);
    }

    /** 정지 보류(ADR-0112)도 같다: 정지가 시도 한도보다 오래 이어져도 해제 뒤 한 번 송금된다. */
    @Test
    void suspensionHeldPayoutIsSentOnceAfterReleaseWithoutOperatorRequeue() {
        Seller seller = sellerWithPaidOrder();
        UUID payoutId = approvedPayoutOfEverything(seller);
        accounts.suspendAccount(seller.accountId(), "held payout test", "test-operator", "suspend-" + payoutId);

        pollWhileHeld(payoutId, "SELLER_ACCOUNT_DISABLED");
        accounts.releaseAccount(seller.accountId(), "held payout test", "test-operator", "release-" + payoutId);

        assertSentExactlyOnce(payoutId);
    }

    /**
     * 이슈 #787: 보류가 길어져 나이 한도(MAX_HOLD_AGE, 60일)로 검토에 간, PayPal에 한 번도 넘기지 않은 지급. 그 나이는 승인 때
     * 고정한 환율 스냅샷의 나이라 requeue가 새로 쓰지 않는다(ADR-0030 재시도는 같은 스냅샷). 61일째 requeue는 낡은 스냅샷으로
     * 송금하게 되므로 분명한 오류로 거절한다. 보류가 풀려도 PayPal 요청은 0건이다. 수정 전에는 requeue가 받아들여지고
     * 다음 청구에서 곧바로 검토로 돌아갔다.
     */
    @Test
    void requeueAtDay61OfUnsentHeldPayoutIsRefusedSoTheStaleFxSnapshotIsNeverDispatched() {
        Seller seller = sellerWithPaidOrder();
        UUID payoutId = approvedPayoutOfEverything(seller);
        accounts.suspendAccount(seller.accountId(), "held payout test", "test-operator", "suspend-" + payoutId);
        makeDue(payoutId);
        worker.dispatchDue();
        ageBy(payoutId, Duration.ofDays(61));
        makeDue(payoutId);
        worker.dispatchDue();
        PayoutDispatchRecord reviewed = dispatches.find(payoutId).orElseThrow();
        assertThat(reviewed.status()).isEqualTo(PayoutDispatchState.NEEDS_REVIEW);
        assertThat(reviewed.lastErrorCode()).isEqualTo("MAX_HOLD_AGE");
        assertThat(payouts.find(payoutId).state()).isEqualTo(SettlementPayoutState.NEEDS_REVIEW);
        accounts.releaseAccount(seller.accountId(), "held payout test", "test-operator", "release-" + payoutId);

        assertThatThrownBy(() -> approvals.requeueNeedsReview(payoutId, "requeue-" + payoutId, "review-operator",
                "dispute closed"))
                .isInstanceOfSatisfying(SettlementException.class, e -> {
                    assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT);
                    assertThat(e.getMessage()).contains("FX snapshot", "NOT_PAID", "new payout");
                });

        for (int poll = 1; poll <= 3; poll++) {
            makeDue(payoutId);
            worker.dispatchDue();
        }
        PayoutDispatchRecord after = dispatches.find(payoutId).orElseThrow();
        assertThat(after.status()).isEqualTo(PayoutDispatchState.NEEDS_REVIEW);
        assertThat(after.firstEnqueuedAt()).as("스냅샷 나이 기준").isEqualTo(reviewed.firstEnqueuedAt());
        assertThat(requeueActions(payoutId)).as("운영자 감사 행").isZero();
        assertThat(PAYOUT_CREATES.get()).as("낡은 스냅샷의 PayPal 송금 요청").isZero();
    }

    /**
     * 이슈 #787: PayPal에 넘긴 적 없는 지급이 스냅샷 나이 60일 안에서 검토에 갔으면(예: #786 이전에 보류가 시도 한도를 써서
     * 검토에 간 행) requeue가 받아들여지고, 지급 상태가 NEEDS_REVIEW여도 29일 창이 아니라 60일 한도로 보류를 기다린다.
     * 풀리면 승인 때 저장한 같은 USD 금액으로 한 번 송금된다. 수정 전에는 requeue 다음 청구에서 29일 한도로 검토에 갔다.
     */
    @Test
    void unsentPayoutRequeuedAtDay40WaitsOutTheHoldAndIsSentOnceWithTheStoredSnapshot() {
        Seller seller = sellerWithPaidOrder();
        UUID payoutId = approvedPayoutOfEverything(seller);
        accounts.suspendAccount(seller.accountId(), "held payout test", "test-operator", "suspend-" + payoutId);
        makeDue(payoutId);
        worker.dispatchDue();
        ageBy(payoutId, Duration.ofDays(40));
        jdbc.update("""
                UPDATE settlement_payout_dispatch_outbox SET status = 'NEEDS_REVIEW', attempt_count = 8,
                    last_error_code = 'MAX_ATTEMPTS_OR_AGE' WHERE payout_id = ?
                """, payoutId);
        jdbc.update("""
                UPDATE settlement_payout SET state = 'NEEDS_REVIEW', failure_code = 'MAX_ATTEMPTS_OR_AGE'
                WHERE payout_id = ?
                """, payoutId);
        long storedUsdCents = dispatches.find(payoutId).orElseThrow().providerAmountMinor();

        approvals.requeueNeedsReview(payoutId, "requeue-" + payoutId, "review-operator", "hold is temporary");

        assertThat(dispatches.find(payoutId).orElseThrow().status()).isEqualTo(PayoutDispatchState.PENDING);
        assertThat(ageSecondsByDbClock(payoutId)).as("requeue 뒤 스냅샷 나이(초)")
                .isGreaterThan(Duration.ofDays(39).toSeconds());
        assertThat(requeueActions(payoutId)).as("운영자 감사 행").isEqualTo(1);
        for (int poll = 1; poll <= 3; poll++) {
            makeDue(payoutId);
            worker.dispatchDue();
        }
        PayoutDispatchRecord stillHeld = dispatches.find(payoutId).orElseThrow();
        assertThat(stillHeld.status()).as("requeue 뒤 보류 중 dispatch").isEqualTo(PayoutDispatchState.PENDING);
        assertThat(stillHeld.lastErrorCode()).isEqualTo("SELLER_ACCOUNT_DISABLED");
        assertThat(PAYOUT_CREATES.get()).as("보류 중 PayPal 송금 요청").isZero();

        accounts.releaseAccount(seller.accountId(), "held payout test", "test-operator", "release-" + payoutId);
        assertSentExactlyOnce(payoutId);
        assertThat(text(LAST_CREATE_BODY.get(), "value")).as("송금 USD 금액")
                .isEqualTo(BigDecimal.valueOf(storedUsdCents, 2).toPlainString());
    }

    /**
     * 이슈 #787: 생성 요청이 PayPal에 닿았을 수 있는 지급은 sender_batch_id 30일 창 때문에 나이를 새로 쓰지 않는다. 29일
     * 한도로 검토에 간 뒤의 requeue는 곧바로 검토로 돌아갈 뿐이므로 분명한 오류로 거절하고, 행·나이·감사 기록을 그대로 둔다.
     */
    @Test
    void requeueOfAgeExpiredPayoutThatMayHaveReachedPayPalIsRefusedAndKeepsItsAge() {
        Seller seller = sellerWithPaidOrder();
        UUID payoutId = approvedPayoutOfEverything(seller);
        CREATE_FAILS.set(true);
        makeDue(payoutId);
        worker.dispatchDue();
        assertThat(PAYOUT_CREATES.get()).as("결과를 모르는 생성 요청").isPositive();
        assertThat(dispatches.find(payoutId).orElseThrow().providerBatchId()).isNull();
        ageBy(payoutId, Duration.ofDays(30));
        makeDue(payoutId);
        worker.dispatchDue();
        PayoutDispatchRecord reviewed = dispatches.find(payoutId).orElseThrow();
        assertThat(reviewed.status()).isEqualTo(PayoutDispatchState.NEEDS_REVIEW);
        assertThat(reviewed.lastErrorCode()).isEqualTo("MAX_ATTEMPTS_OR_AGE");
        int createsBeforeRequeue = PAYOUT_CREATES.get();

        assertThatThrownBy(() -> approvals.requeueNeedsReview(payoutId, "requeue-" + payoutId, "review-operator",
                "try again"))
                .isInstanceOfSatisfying(SettlementException.class, e -> {
                    assertThat(e.code()).isEqualTo(SettlementException.Code.CONFLICT);
                    assertThat(e.getMessage()).contains("may have reached PayPal", "resolve-provider-review");
                });

        PayoutDispatchRecord after = dispatches.find(payoutId).orElseThrow();
        assertThat(after.status()).isEqualTo(PayoutDispatchState.NEEDS_REVIEW);
        assertThat(after.firstEnqueuedAt()).isEqualTo(reviewed.firstEnqueuedAt());
        assertThat(requeueActions(payoutId)).as("운영자 감사 행").isZero();
        assertThat(PAYOUT_CREATES.get()).isEqualTo(createsBeforeRequeue);
    }

    private void pollWhileHeld(UUID payoutId, String reason) {
        for (int poll = 1; poll <= POLLS_WHILE_HELD; poll++) {
            makeDue(payoutId);
            worker.dispatchDue();
        }
        PayoutDispatchRecord record = dispatches.find(payoutId).orElseThrow();
        assertThat(record.status()).as("시도 한도를 넘는 확인 뒤 dispatch").isEqualTo(PayoutDispatchState.PENDING);
        assertThat(record.lastErrorCode()).isEqualTo(reason);
        assertThat(record.attemptCount()).as("보류는 송금 시도로 세지 않는다").isZero();
        // worker 간격(초 단위)마다 다시 청구하는 바쁜 폴링이 아니고, 간격에는 상한(기본 1시간)이 있다.
        // available_at은 DB 시계로 정해지므로 남은 시간도 DB 시계로 잰다(호스트와 컨테이너 시계 차이를 피함).
        double secondsUntilRecheck = jdbc.queryForObject("""
                SELECT EXTRACT(EPOCH FROM available_at - now()) FROM settlement_payout_dispatch_outbox WHERE payout_id = ?
                """, Double.class, payoutId);
        assertThat(secondsUntilRecheck).as("다음 확인까지 남은 초").isBetween(30.0, 3600.0);
        assertThat(payouts.find(payoutId).state()).isEqualTo(SettlementPayoutState.APPROVED);
        assertThat(PAYOUT_CREATES.get()).as("보류 중 PayPal 송금 요청").isZero();
    }

    private void assertSentExactlyOnce(UUID payoutId) {
        makeDue(payoutId);
        worker.dispatchDue();
        assertThat(dispatches.find(payoutId).orElseThrow().status()).isEqualTo(PayoutDispatchState.COMPLETED);
        assertThat(payouts.find(payoutId).state()).isEqualTo(SettlementPayoutState.CONFIRMED);
        makeDue(payoutId);
        worker.dispatchDue();
        assertThat(PAYOUT_CREATES.get()).as("해제 뒤 PayPal 송금 요청").isEqualTo(1);
    }

    /** 다음 확인 시각까지 시간이 흐른 것처럼 행을 지금 처리할 수 있게 한다. */
    private void makeDue(UUID payoutId) {
        jdbc.update("""
                UPDATE settlement_payout_dispatch_outbox SET available_at = now()
                WHERE payout_id = ? AND status IN ('PENDING', 'WAITING_PROVIDER')
                """, payoutId);
    }

    /** 승인 뒤 그만큼 시간이 흐른 것처럼 나이 기준 시각을 당긴다. */
    private void ageBy(UUID payoutId, Duration age) {
        jdbc.update("""
                UPDATE settlement_payout_dispatch_outbox
                SET first_enqueued_at = first_enqueued_at - (? * interval '1 second') WHERE payout_id = ?
                """, age.toSeconds(), payoutId);
    }

    private double ageSecondsByDbClock(UUID payoutId) {
        return jdbc.queryForObject("""
                SELECT EXTRACT(EPOCH FROM now() - first_enqueued_at) FROM settlement_payout_dispatch_outbox
                WHERE payout_id = ?
                """, Double.class, payoutId);
    }

    private int requeueActions(UUID payoutId) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM settlement_payout_operator_action WHERE payout_id = ? AND action = 'PAYOUT_REQUEUED'
                """, Integer.class, payoutId);
    }

    private Seller sellerWithPaidOrder() {
        UUID sellerId = sellers.createSeller().sellerId();
        var product = products.createProduct(sellerId, new ProductRequest.CreateProduct("Held payout product", null));
        String skuId = "held-payout-" + UUID.randomUUID();
        products.registerSku(sellerId, product.productId(), new ProductRequest.RegisterSellerSku(skuId, 10_000, 1));
        String buyerRef = "held-payout-buyer-" + UUID.randomUUID();
        carts.setItemQuantity(sellerId, buyerRef, skuId, 1);
        CheckoutResponse checkout = checkouts.checkout(buyerRef, "held-payout-checkout-" + UUID.randomUUID());
        CheckoutResponse pending = checkoutPayments.submit(checkout.checkoutId());
        OrderViewResponse.Order order = checkoutPayments.completeApproval(checkout.checkoutId(),
                approvalToken(pending.paymentApprovalUrl())).orders().get(0);
        assertThat(order.state()).isEqualTo(OrderState.PAID);
        Map<String, Object> attempt = jdbc.queryForMap("""
                SELECT provider_capture_id, provider_amount_minor, provider_currency
                FROM payment_attempt WHERE checkout_id = ?
                """, checkout.checkoutId());

        UUID accountId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO user_account(account_id, email, password_hash, email_verified_at) VALUES (?, ?, ?, now())
                """, accountId, "held-" + accountId + "@example.test", "hash");
        jdbc.update("INSERT INTO seller_account(account_id, seller_id) VALUES (?, ?)", accountId, sellerId);
        jdbc.update("""
                INSERT INTO seller_payout_profile (seller_id, recipient_account_id, country_code, payout_currency,
                    status, profile_version, created_at, updated_at, verified_at, verified_by)
                VALUES (?, ?, 'US', 'USD', 'ACTIVE', 1, now(), now(), now(), 'test-operator')
                """, sellerId, accountId);
        return new Seller(sellerId, accountId, (String) attempt.get("provider_capture_id"),
                BigDecimal.valueOf((Long) attempt.get("provider_amount_minor"), 2),
                (String) attempt.get("provider_currency"));
    }

    private UUID approvedPayoutOfEverything(Seller seller) {
        Instant now = Instant.now();
        PayoutResponse.SellerPayout payout = payouts.request(seller.sellerId(),
                now.minus(Duration.ofDays(1)), now.plus(Duration.ofDays(1)), "held-" + UUID.randomUUID());
        approvals.approve(payout.payoutId(), "approve-" + UUID.randomUUID(), "test-operator", "held payout test");
        return payout.payoutId();
    }

    /** PayPal 공식 명세(customer_disputes_v1.json)의 분쟁 자원 모양. */
    private static String disputeEvent(String eventType, String disputeId, String status, Seller seller,
            String outcome) {
        String outcomeJson = outcome == null ? "" : ",\"dispute_outcome\":{\"outcome_code\":\"" + outcome + "\"}";
        return """
                {"id":"WH-%s","event_type":"%s","resource_type":"dispute",
                 "resource":{"dispute_id":"%s","status":"%s","reason":"MERCHANDISE_OR_SERVICE_NOT_RECEIVED",
                  "dispute_amount":{"currency_code":"%s","value":"%s"},
                  "disputed_transactions":[{"seller_transaction_id":"%s"}]%s}}
                """.formatted(UUID.randomUUID(), eventType, disputeId, status, seller.providerCurrency(),
                seller.providerAmount().toPlainString(), seller.captureId(), outcomeJson);
    }

    /** 생성 즉시 항목이 SUCCESS인 배치(PR #758 증거 스택의 WireMock stub과 같은 모양). */
    private static MockResponse createdBatch(String body) {
        PAYOUT_CREATES.incrementAndGet();
        LAST_CREATE_BODY.set(body);
        String batchId = "PAYOUT" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        return new MockResponse().setResponseCode(201).addHeader("Content-Type", "application/json").setBody(
                "{\"batch_header\":{\"payout_batch_id\":\"" + batchId + "\",\"batch_status\":\"SUCCESS\","
                + "\"sender_batch_header\":{\"sender_batch_id\":\"" + text(body, "sender_batch_id") + "\"}},"
                + "\"items\":[{\"payout_item_id\":\"ITEM" + batchId + "\",\"transaction_status\":\"SUCCESS\","
                + "\"payout_batch_id\":\"" + batchId + "\","
                + "\"payout_item_fee\":{\"currency\":\"USD\",\"value\":\"0.25\"},"
                + "\"payout_item\":{\"recipient_type\":\"EMAIL\",\"amount\":{\"currency\":\"USD\",\"value\":\""
                + text(body, "value") + "\"},\"receiver\":\"" + text(body, "receiver") + "\","
                + "\"sender_item_id\":\"" + text(body, "sender_item_id") + "\"}}]}");
    }

    private static String text(String json, String key) {
        Matcher matcher = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return matcher.find() ? matcher.group(1) : null;
    }

    private record Seller(UUID sellerId, UUID accountId, String captureId, BigDecimal providerAmount,
            String providerCurrency) {
    }
}

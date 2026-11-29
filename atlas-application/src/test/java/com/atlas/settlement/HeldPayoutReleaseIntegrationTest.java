package com.atlas.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.account.service.AccountService;
import com.atlas.application.service.PayPalWebhookService;
import com.atlas.application.service.payout.PayoutDispatchApprovalService;
import com.atlas.application.service.payout.PayoutDispatchWorker;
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
import com.atlas.settlement.model.PayoutDispatchRecord;
import com.atlas.settlement.model.PayoutDispatchState;
import com.atlas.settlement.model.SettlementPayoutState;
import com.atlas.settlement.service.PayoutDispatchStore;
import com.atlas.settlement.service.SettlementPayoutService;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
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
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.6")
            .withDatabaseName("atlas")
            .withUsername("atlas")
            .withPassword("atlas");

    /** 기본 시도 한도 8을 넘기는 worker 확인 횟수. */
    private static final int POLLS_WHILE_HELD = 12;
    private static final PaymentWebhookSignatureRequest SIGNATURE = new PaymentWebhookSignatureRequest(
            "SHA256withRSA", "https://local.test/cert", "tx-held-payout", "signature-local",
            "2026-11-30T00:00:00Z");
    private static final AtomicInteger PAYOUT_CREATES = new AtomicInteger();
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
    @Autowired private PayoutDispatchWorker worker;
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
                            return createdBatch(request.getBody().clone().readUtf8());
                        }
                        return originalDispatcher.dispatch(request);
                    }
                });
            }
        }
        PAYOUT_CREATES.set(0);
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

package com.atlas.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.application.service.PayPalWebhookRetryScheduler;
import com.atlas.application.service.PayPalWebhookService;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.inventory.model.ReservationStatus;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.model.BuyerCheckoutState;
import com.atlas.order.model.OrderState;
import com.atlas.order.service.CartCheckoutService;
import com.atlas.order.service.CartService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.order.service.OrderService;
import com.atlas.payment.dto.request.PaymentRefundRequest;
import com.atlas.payment.dto.request.PaymentRequest;
import com.atlas.payment.dto.request.PaymentWebhookSignatureRequest;
import com.atlas.payment.dto.response.PaymentProviderResponse;
import com.atlas.payment.dto.response.PaymentRefundProviderResponse;
import com.atlas.payment.dto.response.PaymentRefundResponse;
import com.atlas.payment.dto.response.PaymentResponse;
import com.atlas.payment.dto.response.PaymentWebhookEventResponse;
import com.atlas.payment.dto.response.PaymentWebhookResponse;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.persistence.entity.PaymentAttempt;
import com.atlas.payment.persistence.projection.ClaimedWebhookRetry;
import com.atlas.payment.persistence.projection.WebhookRetryEvent;
import com.atlas.payment.model.PaymentPhase;
import com.atlas.payment.model.PaymentRefundState;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.model.WebhookRequeueOutcome;
import com.atlas.payment.model.WebhookRetryFailure;
import com.atlas.payment.provider.PaymentOperation;
import com.atlas.payment.provider.PaymentProvider;
import com.atlas.payment.repository.PayPalWebhookRetryRepository;
import com.atlas.payment.repository.PaymentAttemptRepository;
import com.atlas.payment.repository.PaymentProviderAdjustmentRepository;
import com.atlas.payment.repository.PaymentRecoveryRepository;
import com.atlas.payment.repository.PaymentRefundRepository;
import com.atlas.payment.repository.PaymentWebhookEventRepository;
import com.atlas.payment.provider.exchange.CachingExchangeRateProvider;
import com.atlas.payment.service.impl.FxConversionService;
import com.atlas.payment.service.PayPalWebhookOperatorService;
import com.atlas.payment.service.PaymentService;
import com.atlas.payment.service.impl.PaymentServiceImpl.OwnerLocks;
import com.atlas.payment.service.impl.PayPalWebhookRetryServiceImpl;
import com.atlas.payment.service.impl.PaymentRefunds;
import com.atlas.payment.service.impl.PaymentServiceImpl;
import com.atlas.payment.service.impl.PaymentWebhooks;
import com.atlas.support.SharedPostgresContainer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.JdkIdGenerator;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Testcontainers
@SpringBootTest
class PaymentLifecycleIntegrationTest extends PayPalIntegrationTestSupport {
    @Container
    private static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create()
            .withDatabaseName("atlas");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.payment.paypal.webhook-retry.worker.poll-interval", () -> "PT24H");
        properties.add("atlas.payment.paypal.webhook-retry.worker.initial-delay", () -> "PT24H");
        properties.add("atlas.payment.paypal.webhook-retry.worker.enabled", () -> "false");
        properties.add("atlas.payment.recovery.worker.enabled", () -> "false");
        properties.add("spring.datasource.hikari.connection-init-sql", () -> "SET lock_timeout TO '2s'");
    }

    @Autowired
    private PaymentService payments;
    @Autowired
    private PayPalWebhookService webhookService;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private CartService carts;
    @Autowired
    private SellerService sellers;
    @Autowired
    private ProductService products;
    @Autowired
    private CartCheckoutService cartCheckouts;
    @Autowired
    private CheckoutPaymentService checkoutPayments;

    @Autowired
    private PaymentAttemptRepository paymentAttempts;
    @Autowired
    private PaymentRefundRepository paymentRefunds;
    @Autowired
    private PaymentWebhookEventRepository paymentWebhookEvents;
    @Autowired
    private PaymentRecoveryRepository paymentRecovery;
    @Autowired
    private PaymentProviderAdjustmentRepository providerAdjustments;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private PaymentProvider paymentProvider;
    @Autowired
    private FxConversionService fxConversionService;
    @Autowired
    private CachingExchangeRateProvider fxCache;

    @BeforeEach
    void clearSharedFxCache() {
        fxCache.clear();
    }
    @Autowired
    private PayPalWebhookOperatorService webhookOperator;
    @Value("${ATLAS_PUBLIC_BASE_URL:http://127.0.0.1:8080}")
    private String publicBaseUrl;

    @Test
    void paypalAuthorizationCaptureAndReplayUseTheLocalProvider() throws Exception {
        UUID orderId = UUID.randomUUID();
        BigDecimal amountWon = BigDecimal.valueOf(12900);

        PaymentResponse pending = payments.submitInitial(orderId, amountWon);
        assertThat(pending.state()).isEqualTo(PaymentState.AUTHORIZATION_PENDING);
        assertThat(pending.providerOrderId()).isNotBlank();
        assertThat(pending.approvalUrl()).contains("localhost");

        RecordedRequest firstRequest = takePayPalRequest();
        if ("/v1/oauth2/token".equals(firstRequest.getPath())) {
            assertThat(firstRequest.getHeader("Authorization")).startsWith("Basic ");
            firstRequest = takePayPalRequest();
        }
        RecordedRequest createOrder = firstRequest;
        assertThat(createOrder.getMethod()).isEqualTo("POST");
        assertThat(createOrder.getPath()).isEqualTo("/v2/checkout/orders");
        assertThat(createOrder.getHeader("Authorization")).isEqualTo("Bearer local-access-token");
        assertThat(createOrder.getHeader("PayPal-Request-Id")).isNotBlank();
        assertThat(createOrder.getBody().readUtf8())
                .contains("\"intent\":\"AUTHORIZE\"")
                .contains("\"currency_code\":\"USD\"")
                .contains("\"value\":\"9.68\"")
                .contains("\"return_url\":\"http://127.0.0.1:18080/api/orders/" + orderId + "/payment/return\"")
                .contains("\"cancel_url\":\"http://127.0.0.1:18080/api/orders/" + orderId + "/payment/cancel?state=");
        // 결제 1건은 외부 환율 조회를 정확히 1회 만든다. 캐시는 TTL(60초) 안에서만 재사용하므로
        // 새 컨텍스트의 첫 결제는 반드시 ECOS 를 호출한다.
        RecordedRequest rateRequest = ECOS.takeRequest(5, TimeUnit.SECONDS);
        assertThat(rateRequest).as("first payment must call the FX API").isNotNull();
        assertThat(rateRequest.getPath()).contains("/json/kr/1/10/731Y001/D/");
        PaymentAttempt attempt = paymentAttempts.findById(pending.attemptId()).orElseThrow();
        assertThat(attempt.getTotalWon()).isEqualTo(12900L);
        assertThat(attempt.getProviderAmountMinor()).isEqualTo(968L);
        assertThat(attempt.getProviderCurrency()).isEqualTo("USD");
        assertThat(attempt.getFxRateWonPerUsd()).isEqualByComparingTo("1332.4");
        assertThat(attempt.getFxRateSource()).isEqualTo("BOK_ECOS_731Y001_0000001");
        assertThat(attempt.getFxRateAsOf()).isNotNull();

        PaymentResponse authorized = payments.completeApproval(orderId, pending.providerOrderId());
        assertThat(authorized.state()).isEqualTo(PaymentState.AUTHORIZED);
        RecordedRequest approvedOrder = takePayPalRequest();
        assertThat(approvedOrder.getMethod()).isEqualTo("GET");
        assertThat(approvedOrder.getPath()).isEqualTo("/v2/checkout/orders/" + pending.providerOrderId());
        RecordedRequest authorize = takePayPalRequest();
        assertThat(authorize.getPath()).isEqualTo("/v2/checkout/orders/" + pending.providerOrderId() + "/authorize");
        assertThat(authorize.getHeader("PayPal-Request-Id")).isNotBlank();
        assertThat(authorize.getBody().readUtf8()).isEqualTo("{}");

        String captureKey = "capture-replay-" + orderId;
        PaymentResponse captured = payments.reconcile(orderId, captureKey);
        assertThat(captured.state()).isEqualTo(PaymentState.CAPTURED);
        RecordedRequest capture = takePayPalRequest();
        assertThat(capture.getPath()).contains("/capture");
        assertThat(capture.getHeader("PayPal-Request-Id")).isNotBlank().hasSizeLessThanOrEqualTo(38);
        assertThat(capture.getBody().readUtf8())
                .contains("\"currency_code\":\"USD\"")
                .contains("\"value\":\"9.68\"")
                .contains("\"final_capture\":true");

        PaymentResponse approvalReplay = payments.completeApproval(orderId, pending.providerOrderId());
        assertThat(approvalReplay.state()).isEqualTo(PaymentState.CAPTURED);
        PaymentResponse replay = payments.reconcile(orderId, captureKey);
        assertThat(replay.attemptId()).isEqualTo(captured.attemptId());
        assertThat(replay.state()).isEqualTo(PaymentState.CAPTURED);
        assertThat(PAYPAL.takeRequest(200, TimeUnit.MILLISECONDS)).isNull();
        assertThat(ECOS.takeRequest(200, TimeUnit.MILLISECONDS)).isNull();
    }






    @Test
    void lostCaptureResponseIsRecoveredFromThePayPalOrder() throws Exception {
        UUID orderId = UUID.randomUUID();
        PaymentResponse pending = payments.submitInitial(orderId, BigDecimal.valueOf(17200));
        PaymentResponse authorized = payments.completeApproval(orderId, pending.providerOrderId());
        assertThat(authorized.state()).isEqualTo(PaymentState.AUTHORIZED);

        String idempotencyKey = "lost-capture-" + orderId;
        disconnectNextCaptureResponse();
        PaymentResponse uncertain = payments.reconcile(orderId, idempotencyKey);
        assertThat(uncertain.state()).isIn(PaymentState.UNKNOWN, PaymentState.CAPTURE_PENDING);
        RecordedRequest firstCapture = nextCaptureRequest();

        PaymentResponse recovered = payments.reconcile(orderId, idempotencyKey);
        assertThat(recovered.state()).isEqualTo(PaymentState.CAPTURED);
        RecordedRequest orderStatus = nextPayPalRequestAtPath(
                "/v2/checkout/orders/" + pending.providerOrderId());
        assertThat(orderStatus.getMethod()).isEqualTo("GET");
        assertThat(captureRequestCount()).isEqualTo(1);
    }

    @Test
    void lostAuthorizationResponseIsUnknownAndRecoversWithTheSameProviderRequestId() throws Exception {
        UUID orderId = UUID.randomUUID();
        PaymentResponse pending = payments.submitInitial(orderId, BigDecimal.valueOf(17200));
        disconnectNextAuthorizationResponse();

        PaymentResponse uncertain = payments.completeApproval(orderId, pending.providerOrderId());
        assertThat(uncertain.state()).isEqualTo(PaymentState.UNKNOWN);
        String authorizePath = "/v2/checkout/orders/" + pending.providerOrderId() + "/authorize";
        RecordedRequest firstAuthorization = nextPayPalRequestAtPath(authorizePath);

        PaymentResponse recovered = payments.reconcile(orderId, "lost-authorization-" + orderId);
        assertThat(recovered.state()).isEqualTo(PaymentState.CAPTURED);
        RecordedRequest retriedAuthorization = nextPayPalRequestAtPath(authorizePath);
        assertThat(retriedAuthorization.getHeader("PayPal-Request-Id"))
                .isEqualTo(firstAuthorization.getHeader("PayPal-Request-Id"));
    }


    @Test
    void webhookSignatureIsVerifiedAndDuplicateCaptureEventIsIdempotent() throws Exception {
        UUID orderId = UUID.randomUUID();
        PaymentResponse pending = payments.submitInitial(orderId, BigDecimal.valueOf(17200));
        payments.completeApproval(orderId, pending.providerOrderId());
        PaymentResponse captured = payments.reconcile(orderId, "webhook-capture-" + orderId);

        String eventId = "WH-" + UUID.randomUUID();
        String captureId = captured.providerCaptureId();
        String rawEvent = captureWebhook(eventId, captured.providerOrderId(), captureId, "12.91", "USD");
        PaymentWebhookSignatureRequest signature = new PaymentWebhookSignatureRequest(
                "SHA256withRSA", "https://local.test/cert", "tx-local", "signature-local", "2026-11-09T00:00:00Z");
        PaymentWebhookEventResponse event = payments.verifyPayPalWebhook(signature, rawEvent);
        assertThat(event.eventId()).isEqualTo(eventId);
        assertThat(event.providerOrderId()).isEqualTo(captured.providerOrderId());
        assertThat(event.resourceId()).isEqualTo(captureId);
        assertThat(event.resourceAmount()).isEqualTo(new BigDecimal("12.91"));
        assertThat(event.resourceCurrency()).isEqualTo("USD");
        RecordedRequest verificationRequest = nextPayPalRequestAtPath(
                "/v1/notifications/verify-webhook-signature");
        assertThat(verificationRequest.getMethod()).isEqualTo("POST");
        assertThat(verificationRequest.getBody().readUtf8())
                .contains("\"webhook_id\":\"local-test-webhook\"")
                .contains("\"id\":\"" + eventId + "\"");
        PaymentWebhookResponse accepted = payments.processVerifiedPayPalWebhook(event);
        assertThat(accepted.accepted()).isTrue();
        PaymentWebhookResponse duplicate = payments.processVerifiedPayPalWebhook(event);
        assertThat(duplicate.duplicate()).isTrue();
        assertThat(payments.find(orderId).state()).isEqualTo(PaymentState.CAPTURED);
        assertThat(payments.find(orderId).providerCaptureId()).isEqualTo(captureId);

        queueWebhookVerificationStatus("FAILURE");
        assertThatThrownBy(() -> payments.verifyPayPalWebhook(signature, rawEvent))
                .isInstanceOf(PaymentException.class);
        assertThat(nextPayPalRequestAtPath("/v1/notifications/verify-webhook-signature")).isNotNull();
    }


    @Test
    void sameCaptureWebhookRedeliveryRetriesOrderReconciliationAfterEventCommit() {
        UUID orderId = UUID.randomUUID();
        PaymentResponse pending = payments.submitInitial(orderId, BigDecimal.valueOf(17200));
        PaymentResponse authorized = payments.completeApproval(orderId, pending.providerOrderId());
        PaymentAttempt attempt = paymentAttempts.findById(authorized.attemptId()).orElseThrow();
        String eventId = "WH-RECONCILE-RETRY-" + UUID.randomUUID();
        String captureId = "CAPTURE-RECONCILE-RETRY-" + UUID.randomUUID();
        String amount = BigDecimal.valueOf(attempt.getProviderAmountMinor(), 2).toPlainString();
        PaymentWebhookSignatureRequest signature = new PaymentWebhookSignatureRequest(
                "SHA256withRSA", "https://local.test/cert", "tx-local", "signature-local",
                "2026-11-09T00:00:00Z");
        String rawBody = captureWebhook(eventId, authorized.providerOrderId(), captureId,
                amount, attempt.getProviderCurrency());
        OrderService orders = mock(OrderService.class);
        AtomicInteger reconciliationCalls = new AtomicInteger();
        IllegalStateException firstReconciliationFailure = new IllegalStateException("Order reconciliation failed");
        doAnswer(invocation -> {
            if (reconciliationCalls.incrementAndGet() == 1) throw firstReconciliationFailure;
            return null;
        }).when(orders).reconcilePayment(eq(orderId), eq(eventId));
        PayPalWebhookService webhook = new PayPalWebhookService(transactionManager, payments, orders,
                mock(CheckoutPaymentService.class), mock(OrderRefundService.class),
                new PayPalWebhookRetryServiceImpl(new PayPalWebhookRetryRepository(jdbc)));

        assertThatThrownBy(() -> webhook.handle(signature, rawBody)).isSameAs(firstReconciliationFailure);
        assertThat(jdbc.queryForObject(
                "SELECT processing_status FROM payment_provider_webhook_event WHERE event_id = ?",
                String.class, eventId)).isEqualTo("PROCESSED");
        assertThat(payments.find(orderId).state()).isEqualTo(PaymentState.CAPTURED);
        assertThat(payments.find(orderId).providerCaptureId()).isEqualTo(captureId);

        webhook.handle(signature, rawBody);

        assertThat(reconciliationCalls).hasValue(2);
        verify(orders, times(2)).reconcilePayment(orderId, eventId);
        assertThat(jdbc.queryForObject(
                "SELECT processing_status FROM payment_provider_webhook_event WHERE event_id = ?",
                String.class, eventId)).isEqualTo("PROCESSED");
    }


    @Test
    void expiredWebhookRetryOwnerCannotCompleteAfterReclaimedCaptureIsApplied() throws Exception {
        long amountWon = 17200L;
        UUID sellerId = sellers.createSeller().sellerId();
        var product = products.createProduct(sellerId, new ProductRequest.CreateProduct("Webhook lease race product", null));
        String skuId = "webhook-lease-race-" + UUID.randomUUID();
        products.registerSku(sellerId, product.productId(), new ProductRequest.RegisterSellerSku(skuId, amountWon, 2));
        String buyerRef = "buyer-webhook-lease-race-" + UUID.randomUUID();
        carts.setItemQuantity(sellerId, buyerRef, skuId, 1);
        CheckoutResponse created = cartCheckouts.checkout(buyerRef, "checkout-webhook-lease-race-" + UUID.randomUUID());
        UUID checkoutId = created.checkoutId();
        CheckoutResponse pending = checkoutPayments.submit(checkoutId);
        assertThat(pending.paymentState()).isEqualTo(PaymentState.AUTHORIZATION_PENDING);
        String providerOrderId = payments.findCheckout(checkoutId).providerOrderId();
        PaymentResponse authorized = payments.completeCheckoutApproval(checkoutId, providerOrderId);
        assertThat(authorized.state()).isEqualTo(PaymentState.AUTHORIZED);
        PaymentAttempt attempt = paymentAttempts.findById(authorized.attemptId()).orElseThrow();

        String eventId = "WH-LEASE-RACE-" + UUID.randomUUID();
        String captureId = "CAPTURE-LEASE-RACE-" + UUID.randomUUID();
        PaymentWebhookEventResponse event = new PaymentWebhookEventResponse(eventId, "PAYMENT.CAPTURE.COMPLETED",
                captureId, "COMPLETED", providerOrderId, null,
                BigDecimal.valueOf(attempt.getProviderAmountMinor(), 2), attempt.getProviderCurrency());
        CountDownLatch firstWorkerAtPostPaymentTransaction = new CountDownLatch(1);
        CountDownLatch releaseFirstWorker = new CountDownLatch(1);
        AtomicInteger checkoutReconciliationCalls = new AtomicInteger();
        AtomicInteger successfulCompletions = new AtomicInteger();
        AtomicReference<String> rejectedCompletionOwner = new AtomicReference<>();
        CheckoutPaymentService checkoutPaymentsProbe = mock(CheckoutPaymentService.class);
        doAnswer(invocation -> {
            if (checkoutReconciliationCalls.incrementAndGet() == 1) {
                firstWorkerAtPostPaymentTransaction.countDown();
                assertThat(releaseFirstWorker.await(10, TimeUnit.SECONDS)).isTrue();
            }
            return checkoutPayments.reconcile(invocation.getArgument(0, UUID.class),
                    invocation.getArgument(1, String.class));
        }).when(checkoutPaymentsProbe).reconcile(eq(checkoutId), eq(eventId));

        PayPalWebhookRetryRepository retryRepository = new PayPalWebhookRetryRepository(jdbc) {
            @Override
            public boolean complete(String candidateEventId, String leaseOwner) {
                boolean completed = super.complete(candidateEventId, leaseOwner);
                if (completed) successfulCompletions.incrementAndGet();
                else rejectedCompletionOwner.set(leaseOwner);
                return completed;
            }
        };
        retryRepository.enqueue(retryEvent(event));
        PayPalWebhookService retryWebhookService = new PayPalWebhookService(transactionManager, payments,
                mock(OrderService.class), checkoutPaymentsProbe, mock(OrderRefundService.class), new PayPalWebhookRetryServiceImpl(retryRepository));
        PayPalWebhookRetryScheduler workerA =
                new PayPalWebhookRetryScheduler(new PayPalWebhookRetryServiceImpl(retryRepository), retryWebhookService, new SimpleMeterRegistry(), Duration.ofSeconds(15));
        PayPalWebhookRetryScheduler workerB =
                new PayPalWebhookRetryScheduler(new PayPalWebhookRetryServiceImpl(retryRepository), retryWebhookService, new SimpleMeterRegistry(), Duration.ofSeconds(15));
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> firstWorker = workers.submit(workerA::retryDueEvents);
            assertThat(firstWorkerAtPostPaymentTransaction.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(firstWorker.isDone()).isFalse();
            String firstLeaseOwner = jdbc.queryForObject(
                    "SELECT lease_owner FROM paypal_webhook_retry WHERE event_id = ?", String.class, eventId);
            assertThat(firstLeaseOwner).isNotBlank();
            assertThat(jdbc.queryForObject(
                    "SELECT state FROM paypal_webhook_retry WHERE event_id = ?", String.class, eventId))
                    .isEqualTo("PENDING");
            assertThat(jdbc.queryForObject(
                    "SELECT lease_until > clock_timestamp() FROM paypal_webhook_retry WHERE event_id = ?",
                    Boolean.class, eventId)).isTrue();
            assertThat(jdbc.queryForObject(
                    "SELECT processing_status FROM payment_provider_webhook_event WHERE event_id = ?",
                    String.class, eventId)).isEqualTo("PROCESSED");
            assertThat(payments.findCheckout(checkoutId).state()).isEqualTo(PaymentState.CAPTURED);
            CheckoutResponse awaitingReconciliation = checkoutPayments.find(checkoutId);
            assertThat(awaitingReconciliation.state()).isEqualTo(BuyerCheckoutState.PAYMENT_PENDING);
            assertThat(awaitingReconciliation.orders()).hasSize(1);
            assertThat(awaitingReconciliation.orders().getFirst().state()).isEqualTo(OrderState.PAYMENT_PENDING);
            assertThat(awaitingReconciliation.orders().getFirst().inventoryState())
                    .isEqualTo(ReservationStatus.RESERVED);

            assertThat(jdbc.update(
                    "UPDATE paypal_webhook_retry SET lease_until = clock_timestamp() - INTERVAL '1 second' "
                            + "WHERE event_id = ?", eventId)).isEqualTo(1);
            Future<?> secondWorker = workers.submit(workerB::retryDueEvents);
            secondWorker.get(10, TimeUnit.SECONDS);
            assertThat(firstWorker.isDone()).isFalse();
            assertThat(checkoutReconciliationCalls).hasValue(2);
            assertThat(successfulCompletions).hasValue(1);
            assertThat(rejectedCompletionOwner.get()).isNull();

            releaseFirstWorker.countDown();
            firstWorker.get(10, TimeUnit.SECONDS);
        } finally {
            releaseFirstWorker.countDown();
            workers.shutdownNow();
            assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(checkoutReconciliationCalls).hasValue(2);
        assertThat(successfulCompletions).hasValue(1);
        assertThat(rejectedCompletionOwner.get()).isNotBlank();
        assertThat(rejectedCompletionOwner.get()).isEqualTo(
                jdbc.queryForObject("SELECT lease_token FROM paypal_webhook_retry_attempt_history "
                                + "WHERE event_id = ? AND attempt_number = 1",
                        String.class, eventId));
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM paypal_webhook_retry WHERE event_id = ?", Integer.class, eventId)).isZero();
        List<String> retryHistory = jdbc.query(
                "SELECT attempt_number || ':' || outcome FROM paypal_webhook_retry_attempt_history "
                        + "WHERE event_id = ? ORDER BY attempt_number",
                (rs, rowNum) -> rs.getString(1), eventId);
        assertThat(retryHistory).containsExactly("1:LEASE_EXPIRED", "2:PROCESSED");
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM paypal_webhook_retry_attempt_history "
                        + "WHERE event_id = ? AND outcome = 'PROCESSED'",
                Integer.class, eventId)).isEqualTo(1);

        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_provider_webhook_event WHERE event_id = ?",
                Integer.class, eventId)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT processing_status FROM payment_provider_webhook_event WHERE event_id = ?",
                String.class, eventId)).isEqualTo("PROCESSED");
        PaymentResponse captured = payments.findCheckout(checkoutId);
        assertThat(captured.state()).isEqualTo(PaymentState.CAPTURED);
        assertThat(captured.providerCaptureId()).isEqualTo(captureId);
        CheckoutResponse reconciled = checkoutPayments.find(checkoutId);
        assertThat(reconciled.state()).isEqualTo(BuyerCheckoutState.PAID);
        assertThat(reconciled.paymentState()).isEqualTo(PaymentState.CAPTURED);
        assertThat(reconciled.orders()).hasSize(1);
        var paidOrder = reconciled.orders().getFirst();
        assertThat(paidOrder.state()).isEqualTo(OrderState.PAID);
        assertThat(paidOrder.paymentState()).isEqualTo(PaymentState.CAPTURED);
        assertThat(paidOrder.inventoryState()).isEqualTo(ReservationStatus.CLAIMED);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM settlement_journal WHERE source_attempt_id = ?",
                Integer.class, captured.attemptId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM order_fulfillment WHERE order_id = ?",
                Integer.class, paidOrder.orderId())).isEqualTo(1);
    }

    @Test
    void unmatchedCaptureWebhookRemainsRetryableWhileMappedMismatchIsQuarantined() throws Exception {
        assertCaptureWebhookMismatchIsQuarantined("12.92", "USD");
        assertCaptureWebhookMismatchIsQuarantined("12.91", "KRW");
        assertUnknownCaptureWebhookCanBeRetried();
    }

    private void assertCaptureWebhookMismatchIsQuarantined(String amount, String currency) throws Exception {
        UUID orderId = UUID.randomUUID();
        PaymentResponse pending = payments.submitInitial(orderId, BigDecimal.valueOf(17200));
        PaymentResponse authorized = payments.completeApproval(orderId, pending.providerOrderId());
        String eventId = "WH-" + UUID.randomUUID();
        String captureId = "CAPTURE-WH-" + UUID.randomUUID();
        PaymentWebhookSignatureRequest signature = new PaymentWebhookSignatureRequest(
                "SHA256withRSA", "https://local.test/cert", "tx-local", "signature-local",
                "2026-11-09T00:00:00Z");
        String rawBody = captureWebhook(eventId, authorized.providerOrderId(), captureId, amount, currency);

        webhookService.handle(signature, rawBody);
        assertThat(nextPayPalRequestAtPath("/v1/notifications/verify-webhook-signature")).isNotNull();
        assertThat(jdbc.queryForObject(
                "SELECT processing_status FROM payment_provider_webhook_event WHERE event_id = ?",
                String.class, eventId)).isEqualTo("FAILED");
        PaymentResponse unchanged = payments.find(orderId);
        assertThat(unchanged).usingRecursiveComparison().isEqualTo(authorized);
        assertThat(unchanged.state()).isEqualTo(PaymentState.AUTHORIZED);
        assertThat(unchanged.providerCaptureId()).isNull();

        PaymentWebhookEventResponse rejectedEvent = payments.verifyPayPalWebhook(signature, rawBody);
        assertThat(nextPayPalRequestAtPath("/v1/notifications/verify-webhook-signature")).isNotNull();
        PaymentWebhookResponse duplicate = payments.processVerifiedPayPalWebhook(rejectedEvent);
        assertThat(duplicate.duplicate()).isTrue();
        assertThat(payments.find(orderId).state()).isEqualTo(PaymentState.AUTHORIZED);
    }

    private void assertUnknownCaptureWebhookCanBeRetried() throws Exception {
        UUID orderId = UUID.randomUUID();
        PaymentResponse pending = payments.submitInitial(orderId, BigDecimal.valueOf(17200));
        PaymentResponse authorized = payments.completeApproval(orderId, pending.providerOrderId());
        String eventId = "WH-" + UUID.randomUUID();
        String captureId = "CAPTURE-WH-" + UUID.randomUUID();
        PaymentWebhookSignatureRequest signature = new PaymentWebhookSignatureRequest(
                "SHA256withRSA", "https://local.test/cert", "tx-local", "signature-local",
                "2026-11-09T00:00:00Z");
        String unmatchedRawBody = captureWebhook(
                eventId, authorized.providerOrderId() + "-unknown", captureId, "12.91", "USD");
        webhookService.handle(signature, unmatchedRawBody);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM paypal_webhook_retry WHERE event_id = ?", Integer.class, eventId)).isEqualTo(1);
        assertThat(nextPayPalRequestAtPath("/v1/notifications/verify-webhook-signature")).isNotNull();
        PaymentWebhookEventResponse unmatched = payments.verifyPayPalWebhook(signature, unmatchedRawBody);
        assertThat(nextPayPalRequestAtPath("/v1/notifications/verify-webhook-signature")).isNotNull();
        PaymentWebhookResponse retryable = payments.processVerifiedPayPalWebhook(unmatched);
        assertThat(retryable.accepted()).isFalse();
        assertThat(retryable.retryable()).isTrue();
        assertThat(retryable.duplicate()).isFalse();
        assertThat(payments.find(orderId)).usingRecursiveComparison().isEqualTo(authorized);

        jdbc.update("UPDATE payment_attempt SET provider_order_id = ? WHERE attempt_id = ?",
                authorized.providerOrderId() + "-unknown", authorized.attemptId());
        PayPalWebhookService retryWebhookService = new PayPalWebhookService(transactionManager, payments,
                mock(OrderService.class), mock(CheckoutPaymentService.class), mock(OrderRefundService.class),
                new PayPalWebhookRetryServiceImpl(new PayPalWebhookRetryRepository(jdbc)));
        new PayPalWebhookRetryScheduler(
                new PayPalWebhookRetryServiceImpl(new PayPalWebhookRetryRepository(jdbc)), retryWebhookService, new SimpleMeterRegistry(), Duration.ofSeconds(15)).retryDueEvents();
        assertThat(payments.find(orderId).state()).isEqualTo(PaymentState.CAPTURED);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM paypal_webhook_retry WHERE event_id = ?", Integer.class, eventId)).isZero();
    }


    @Test
    void captureClaimLetsOnlyOneInstanceCallPayPalAndKeepsTerminalState() throws Exception {
        UUID orderId = UUID.randomUUID();
        BigDecimal amountWon = BigDecimal.valueOf(12900);
        BarrierPaymentProvider barrier = new BarrierPaymentProvider(paymentProvider);
        PaymentServiceImpl first = paymentService(barrier);
        PaymentServiceImpl second = paymentService(barrier);
        ExecutorService executor = Executors.newFixedThreadPool(3);
        try {
            PaymentResponse pending = first.submitInitial(orderId, amountWon);
            assertThat(jdbc.queryForObject("""
                    SELECT status FROM payment_recovery_job WHERE payment_attempt_id = ?
                    """, String.class, pending.attemptId())).isEqualTo("PENDING");
            PaymentResponse authorized = first.completeApproval(orderId, pending.providerOrderId());
            assertThat(authorized.state()).isEqualTo(PaymentState.AUTHORIZED);

            Future<PaymentResponse> capture = executor.submit(
                    () -> first.reconcile(orderId, "capture-first-" + orderId));
            assertThat(barrier.firstCaptureStarted.await(5, TimeUnit.SECONDS)).isTrue();

            PaymentResponse voidAttempt = second.voidAuthorization(orderId, "void-race-" + orderId);
            assertThat(voidAttempt.state()).isEqualTo(PaymentState.CAPTURE_PENDING);
            assertThat(barrier.voidCalls.get()).isZero();

            // 다른 인스턴스의 같은 phase 요청은 DB claim이 살아 있는 동안 provider를 다시 부르지 않는다.
            PaymentResponse samePhaseRetry = second.reconcile(orderId, "capture-retry-" + orderId);
            assertThat(samePhaseRetry.state()).isEqualTo(PaymentState.CAPTURE_PENDING);
            assertThat(barrier.captureCalls.get())
                    .as("one active claim must let only the first instance reach PayPal")
                    .isEqualTo(1);
            Future<PaymentState> observed = executor.submit(() -> new TransactionTemplate(transactionManager)
                    .execute(status -> paymentAttempts.findWithLockByOrderId(orderId).orElseThrow()).getState());
            assertThat(observed.get(5, TimeUnit.SECONDS)).isEqualTo(PaymentState.CAPTURE_PENDING);

            barrier.releaseFirstCapture.countDown();
            assertThat(capture.get(10, TimeUnit.SECONDS).state()).isEqualTo(PaymentState.CAPTURED);

            // 성공이 확정된 뒤의 재시도는 terminal 상태를 그대로 돌려주고 provider를 부르지 않는다.
            assertThat(second.reconcile(orderId, "capture-after-" + orderId).state())
                    .isEqualTo(PaymentState.CAPTURED);
            assertThat(barrier.captureCalls.get()).isEqualTo(1);
            assertThat(barrier.captureRequestIds).hasSize(1);
            assertThat(barrier.voidCalls.get()).isZero();
        } finally {
            barrier.releaseFirstCapture.countDown();
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void completeApprovalDbClaimLetsOnlyOneInstanceReadProvider() throws Exception {
        UUID orderId = UUID.randomUUID();
        payments.prepareInitial(orderId, BigDecimal.valueOf(17200));
        PaymentAttempt attempt = paymentAttempts.findByOrderId(orderId).orElseThrow();
        String providerOrderId = "provider-order-" + UUID.randomUUID();
        attempt.setState(PaymentState.AUTHORIZATION_PENDING);
        attempt.setPaymentPhase(PaymentPhase.AUTHORIZATION);
        attempt.setAuthorizationActive(true);
        attempt.setProviderOrderId(providerOrderId);
        paymentAttempts.saveAndFlush(attempt);

        CountDownLatch providerStarted = new CountDownLatch(1);
        CountDownLatch releaseProvider = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        PaymentProvider provider = mock(PaymentProvider.class);
        when(provider.providerCurrency()).thenReturn("KRW");
        when(provider.requiresFxSnapshot()).thenReturn(false);
        when(provider.completeApproval(any(PaymentRequest.class), eq(providerOrderId))).thenAnswer(invocation -> {
            calls.incrementAndGet();
            providerStarted.countDown();
            assertThat(releaseProvider.await(10, TimeUnit.SECONDS)).isTrue();
            return new PaymentProviderResponse(PaymentProviderResponse.Outcome.AUTHORIZED,
                    providerOrderId, null, null, null);
        });
        PaymentServiceImpl first = paymentService(provider);
        PaymentServiceImpl second = paymentService(provider);
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<PaymentResponse> firstCall = executor.submit(
                    () -> first.completeApproval(orderId, providerOrderId));
            assertThat(providerStarted.await(10, TimeUnit.SECONDS)).isTrue();
            PaymentResponse secondCall = second.completeApproval(orderId, providerOrderId);
            assertThat(secondCall.state()).isEqualTo(PaymentState.AUTHORIZATION_PENDING);
            assertThat(calls).hasValue(1);
            releaseProvider.countDown();
            assertThat(firstCall.get(10, TimeUnit.SECONDS).state()).isEqualTo(PaymentState.AUTHORIZED);
        } finally {
            releaseProvider.countDown();
        }
        assertThat(paymentAttempts.findByOrderId(orderId).orElseThrow().getProviderCallClaimToken()).isNull();
    }

    @Test
    void refundDbClaimLetsOnlyOneInstanceCallProvider() throws Exception {
        UUID orderId = UUID.randomUUID();
        payments.prepareInitial(orderId, BigDecimal.valueOf(17200));
        PaymentAttempt attempt = paymentAttempts.findByOrderId(orderId).orElseThrow();
        attempt.setState(PaymentState.CAPTURED);
        attempt.setPaymentPhase(PaymentPhase.CAPTURE);
        attempt.setAuthorizationActive(false);
        attempt.setProviderCaptureId("CAPTURE-" + UUID.randomUUID());
        attempt.setProviderOrderId("ORDER-" + UUID.randomUUID());
        paymentAttempts.saveAndFlush(attempt);

        CountDownLatch providerStarted = new CountDownLatch(1);
        CountDownLatch releaseProvider = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        PaymentProvider provider = mock(PaymentProvider.class);
        when(provider.providerCurrency()).thenReturn("KRW");
        when(provider.requiresFxSnapshot()).thenReturn(false);
        when(provider.refund(any(PaymentRefundRequest.class))).thenAnswer(invocation -> {
            calls.incrementAndGet();
            providerStarted.countDown();
            assertThat(releaseProvider.await(10, TimeUnit.SECONDS)).isTrue();
            return new PaymentRefundProviderResponse(PaymentRefundProviderResponse.Outcome.COMPLETED,
                    "REFUND-" + UUID.randomUUID(), "COMPLETED", BigDecimal.valueOf(10_000, 2), "KRW");
        });
        PaymentServiceImpl first = paymentService(provider);
        PaymentServiceImpl second = paymentService(provider);
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<PaymentRefundResponse> firstCall = executor.submit(
                    () -> first.refundOrder(orderId, "refund-db-claim", 10_000));
            assertThat(providerStarted.await(10, TimeUnit.SECONDS)).isTrue();
            Future<PaymentRefundResponse> secondCall = executor.submit(
                    () -> second.refundOrder(orderId, "refund-db-claim", 10_000));
            Thread.sleep(200);
            assertThat(secondCall.isDone()).as("second direct refund waits for the active DB claim").isFalse();
            assertThat(calls).hasValue(1);
            releaseProvider.countDown();
            assertThat(firstCall.get(10, TimeUnit.SECONDS).status()).isEqualTo(PaymentRefundState.COMPLETED);
            assertThat(secondCall.get(10, TimeUnit.SECONDS).status()).isEqualTo(PaymentRefundState.COMPLETED);
            assertThat(calls).hasValue(1);
        } finally {
            releaseProvider.countDown();
        }
        assertThat(jdbc.queryForObject(
                "SELECT provider_call_claim_token IS NULL FROM payment_refund_operation WHERE attempt_id = ?",
                Boolean.class, attempt.getAttemptId())).isTrue();
    }

    @Test
    void lateCaptureResultFromExpiredClaimIsRejectedByTokenFence() throws Exception {
        UUID orderId = UUID.randomUUID();
        StaleCaptureProvider provider = new StaleCaptureProvider(paymentProvider);
        PaymentServiceImpl first = paymentService(provider);
        PaymentServiceImpl second = paymentService(provider);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            PaymentResponse pending = first.submitInitial(orderId, BigDecimal.valueOf(12900));
            PaymentResponse authorized = first.completeApproval(orderId, pending.providerOrderId());
            assertThat(authorized.state()).isEqualTo(PaymentState.AUTHORIZED);

            Future<PaymentResponse> lateResponse = executor.submit(
                    () -> first.reconcile(orderId, "capture-late-" + orderId));
            assertThat(provider.firstCaptureStarted.await(5, TimeUnit.SECONDS)).isTrue();

            // provider 응답보다 claim lease가 먼저 만료된 상황을 만든다.
            assertThat(jdbc.update("""
                    UPDATE payment_attempt SET provider_call_claim_until = clock_timestamp() - interval '1 second'
                    WHERE attempt_id = ?
                    """, authorized.attemptId())).isEqualTo(1);

            // 두 번째 owner는 provider 확정 전(PENDING)이라 terminal이 아니다.
            // 따라서 첫 호출의 늦은 CAPTURED를 막을 수 있는 것은 claim token fence뿐이다.
            assertThat(second.reconcile(orderId, "capture-new-" + orderId).state())
                    .isEqualTo(PaymentState.CAPTURE_PENDING);
            assertThat(provider.captureCalls.get()).isEqualTo(2);
            assertThat(storedCaptureId(authorized.attemptId())).isNull();

            provider.releaseFirstCapture.countDown();
            assertThat(lateResponse.get(10, TimeUnit.SECONDS).state()).isEqualTo(PaymentState.CAPTURE_PENDING);
            assertThat(storedCaptureId(authorized.attemptId())).isNull();
        } finally {
            provider.releaseFirstCapture.countDown();
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void expiredApprovalSweepDoesNotVoidWhileAnotherInstanceOwnsTheClaim() {
        UUID orderId = UUID.randomUUID();
        PaymentResponse pending = payments.submitInitial(orderId, BigDecimal.valueOf(12900));
        assertThat(pending.state()).isEqualTo(PaymentState.AUTHORIZATION_PENDING);
        PaymentAttempt attempt = paymentAttempts.findByOrderId(orderId).orElseThrow();
        // 다른 인스턴스가 지금 /authorize를 호출 중인 상태를 만든다.
        assertThat(jdbc.update("""
                UPDATE payment_attempt
                SET provider_call_claim_token = ?, provider_call_claim_until = clock_timestamp() + interval '30 seconds'
                WHERE attempt_id = ?
                """, UUID.randomUUID(), attempt.getAttemptId())).isEqualTo(1);

        PaymentResponse resolved = payments.resolveExpiredApproval(attempt.getAttemptId(), "expired-approval");

        // pending은 "승인 전"의 증거가 아니므로 VOIDED로 닫지 않는다. 그 authorization을 잃으면 void할 id도 잃는다.
        assertThat(resolved.state()).isEqualTo(PaymentState.AUTHORIZATION_PENDING);
        assertThat(paymentAttempts.findByOrderId(orderId).orElseThrow().getState())
                .isEqualTo(PaymentState.AUTHORIZATION_PENDING);
    }

    private String storedCaptureId(UUID attemptId) {
        return jdbc.queryForObject(
                "SELECT provider_capture_id FROM payment_attempt WHERE attempt_id = ?", String.class, attemptId);
    }

    private static String captureWebhook(String eventId, String providerOrderId, String captureId,
            String amount, String currency) {
        return "{\"id\":\"" + eventId
                + "\",\"event_type\":\"PAYMENT.CAPTURE.COMPLETED\",\"resource\":{\"id\":\"" + captureId
                + "\",\"status\":\"COMPLETED\",\"amount\":{\"currency_code\":\"" + currency
                + "\",\"value\":\"" + amount
                + "\"},\"supplementary_data\":{\"related_ids\":{\"order_id\":\"" + providerOrderId + "\"}}}}";
    }

    private boolean paymentAttemptRowLockedNowait(UUID orderId) {
        try {
            jdbc.queryForObject("SELECT TRUE FROM payment_attempt WHERE order_id = ? FOR UPDATE NOWAIT",
                    Boolean.class, orderId);
            return false;
        } catch (CannotAcquireLockException lockUnavailable) {
            return true;
        }
    }

    private static void awaitBlocked(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread != null && thread.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertThat(thread).isNotNull();
        assertThat(thread.getState()).isEqualTo(Thread.State.BLOCKED);
    }

    private RecordedRequest nextPayPalRequestAtPath(String path) throws InterruptedException {
        RecordedRequest request;
        while ((request = takePayPalRequest()) != null) {
            if (request.getPath().equals(path)) {
                return request;
            }
        }
        return null;
    }
    private RecordedRequest nextCaptureRequest() throws InterruptedException {
        RecordedRequest request;
        while ((request = takePayPalRequest()) != null) {
            if (request.getPath().contains("/capture")) {
                return request;
            }
        }
        return null;
    }

    /** 첫 capture 호출을 붙잡아 두고, 두 호출에 서로 다른 capture id를 돌려줘 늦은 응답의 덮어쓰기를 관측한다. */
    private static final class StaleCaptureProvider implements PaymentProvider {
        private final PaymentProvider delegate;
        private final CountDownLatch firstCaptureStarted = new CountDownLatch(1);
        private final CountDownLatch releaseFirstCapture = new CountDownLatch(1);
        private final AtomicInteger captureCalls = new AtomicInteger();
        private final String olderCaptureId = "capture-old-" + UUID.randomUUID();

        private StaleCaptureProvider(PaymentProvider delegate) {
            this.delegate = delegate;
        }

        @Override
        public String providerCurrency() { return delegate.providerCurrency(); }

        @Override
        public boolean requiresFxSnapshot() { return delegate.requiresFxSnapshot(); }

        @Override
        public PaymentProviderResponse perform(PaymentRequest request) {
            if (request.operation() != PaymentOperation.CAPTURE) return delegate.perform(request);
            int call = captureCalls.incrementAndGet();
            if (call == 1) {
                firstCaptureStarted.countDown();
                BarrierPaymentProvider.await(releaseFirstCapture);
                return new PaymentProviderResponse(PaymentProviderResponse.Outcome.CAPTURED,
                        request.providerOrderId(), request.providerAuthorizationId(), olderCaptureId, null);
            }
            return new PaymentProviderResponse(PaymentProviderResponse.Outcome.PENDING,
                    request.providerOrderId(), request.providerAuthorizationId(), null, null);
        }

        @Override
        public PaymentProviderResponse completeApproval(PaymentRequest request, String returnedProviderOrderId) {
            return delegate.completeApproval(request, returnedProviderOrderId);
        }

        @Override
        public PaymentRefundProviderResponse refund(PaymentRefundRequest request) {
            return delegate.refund(request);
        }

        @Override
        public PaymentRefundProviderResponse getRefund(String refundId) {
            return delegate.getRefund(refundId);
        }

        @Override
        public PaymentWebhookEventResponse verifyWebhook(PaymentWebhookSignatureRequest signature, String rawBody) {
            return delegate.verifyWebhook(signature, rawBody);
        }
    }

    private static final class BarrierPaymentProvider implements PaymentProvider {
        private final PaymentProvider delegate;
        private final CountDownLatch firstCaptureStarted = new CountDownLatch(1);
        private final CountDownLatch releaseFirstCapture = new CountDownLatch(1);
        private final AtomicInteger captureCalls = new AtomicInteger();
        private final AtomicInteger voidCalls = new AtomicInteger();
        private final List<String> captureRequestIds = new CopyOnWriteArrayList<>();

        private BarrierPaymentProvider(PaymentProvider delegate) {
            this.delegate = delegate;
        }
        @Override
        public String providerCurrency() { return delegate.providerCurrency(); }

        @Override
        public boolean requiresFxSnapshot() { return delegate.requiresFxSnapshot(); }

        @Override
        public PaymentProviderResponse perform(PaymentRequest request) {
            if (request.operation() == PaymentOperation.CAPTURE) {
                int call = captureCalls.incrementAndGet();
                captureRequestIds.add(request.captureRequestId());
                if (call == 1) {
                    firstCaptureStarted.countDown();
                    await(releaseFirstCapture);
                }
            } else if (request.operation() == PaymentOperation.VOID) {
                voidCalls.incrementAndGet();
            }
            return delegate.perform(request);
        }

        @Override
        public PaymentProviderResponse completeApproval(PaymentRequest request, String returnedProviderOrderId) {
            return delegate.completeApproval(request, returnedProviderOrderId);
        }

        @Override
        public PaymentRefundProviderResponse refund(PaymentRefundRequest request) {
            return delegate.refund(request);
        }

        @Override
        public PaymentRefundProviderResponse getRefund(String refundId) {
            return delegate.getRefund(refundId);
        }

        @Override
        public PaymentWebhookEventResponse verifyWebhook(PaymentWebhookSignatureRequest signature, String rawBody) {
            return delegate.verifyWebhook(signature, rawBody);
        }

        private static void await(CountDownLatch latch) {
            try {
                if (!latch.await(15, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out while provider request was held");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while provider request was held", exception);
            }
        }
    }

    private static final class LockOrderPaymentProvider implements PaymentProvider {
        private final PaymentProvider delegate;
        private final String captureId;
        private final CountDownLatch captureStarted = new CountDownLatch(1);
        private final CountDownLatch releaseCapture = new CountDownLatch(1);
        private final AtomicInteger captureCalls = new AtomicInteger();

        private LockOrderPaymentProvider(PaymentProvider delegate, String captureId) {
            this.delegate = delegate;
            this.captureId = captureId;
        }

        @Override
        public String providerCurrency() { return delegate.providerCurrency(); }

        @Override
        public boolean requiresFxSnapshot() { return delegate.requiresFxSnapshot(); }

        @Override
        public PaymentProviderResponse perform(PaymentRequest request) {
            if (request.operation() != PaymentOperation.CAPTURE) return delegate.perform(request);
            captureCalls.incrementAndGet();
            captureStarted.countDown();
            BarrierPaymentProvider.await(releaseCapture);
            return new PaymentProviderResponse(PaymentProviderResponse.Outcome.CAPTURED,
                    request.providerOrderId(), request.providerAuthorizationId(), captureId, null);
        }

        @Override
        public PaymentProviderResponse completeApproval(PaymentRequest request, String returnedProviderOrderId) {
            return delegate.completeApproval(request, returnedProviderOrderId);
        }

        @Override
        public PaymentRefundProviderResponse refund(PaymentRefundRequest request) {
            return delegate.refund(request);
        }

        @Override
        public PaymentRefundProviderResponse getRefund(String refundId) {
            return delegate.getRefund(refundId);
        }

        @Override
        public PaymentWebhookEventResponse verifyWebhook(PaymentWebhookSignatureRequest signature, String rawBody) {
            return delegate.verifyWebhook(signature, rawBody);
        }
    }

    private static final class ObservedPaymentService extends PaymentServiceImpl {
        private final CountDownLatch webhookLockAttempted;
        private final AtomicReference<Thread> webhookLockThread;

        private ObservedPaymentService(PaymentAttemptRepository attempts, PaymentRecoveryRepository recovery,
                PlatformTransactionManager transactionManager, PaymentProvider provider,
                FxConversionService fxConversionService, OwnerLocks locks,
                PaymentRefunds refundWorkflow, PaymentWebhooks webhookProcessor, JdkIdGenerator ids,
                String publicBaseUrl, CountDownLatch webhookLockAttempted,
                AtomicReference<Thread> webhookLockThread) {
            super(attempts, recovery, transactionManager, provider, fxConversionService, locks, refundWorkflow,
                    webhookProcessor, ids, Clock.systemUTC(), publicBaseUrl, Duration.ofSeconds(30), Duration.ofMinutes(30),
                    Duration.ofSeconds(2), Duration.ofSeconds(10));
            this.webhookLockAttempted = webhookLockAttempted;
            this.webhookLockThread = webhookLockThread;
        }

        @Override
        public <T> T withPayPalWebhookOwnerLock(PaymentWebhookEventResponse event, Supplier<T> action) {
            webhookLockThread.set(Thread.currentThread());
            webhookLockAttempted.countDown();
            return super.withPayPalWebhookOwnerLock(event, action);
        }
    }


    @Test
    void concurrentDistinctRequeuesSerializeOnExhaustedEvent() throws Exception {
        String eventId = "operator-race-" + UUID.randomUUID();
        insertExhaustedRetry(eventId);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        Callable<Boolean> first = requeueAfterBarrier(eventId, "race-key-a-" + UUID.randomUUID(), ready, start);
        Callable<Boolean> second = requeueAfterBarrier(eventId, "race-key-b-" + UUID.randomUUID(), ready, start);
        try {
            Future<Boolean> firstResult = pool.submit(first);
            Future<Boolean> secondResult = pool.submit(second);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            int successes = (firstResult.get(10, TimeUnit.SECONDS) ? 1 : 0)
                    + (secondResult.get(10, TimeUnit.SECONDS) ? 1 : 0);
            assertThat(successes).isEqualTo(1);
            assertThat(jdbc.queryForObject(
                    "SELECT COUNT(*) FROM paypal_webhook_retry_operator_audit WHERE event_id = ?",
                    Integer.class, eventId)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
                jdbc.update("DELETE FROM paypal_webhook_retry WHERE event_id = ?", eventId);
        }
    }

    @Test
    void concurrentSameKeyReplaysOneDurableOutcome() throws Exception {
        String eventId = "operator-same-key-" + UUID.randomUUID();
        String key = "operator-idempotency-" + UUID.randomUUID();
        insertExhaustedRetry(eventId);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        Callable<Boolean> first = requeueAfterBarrier(eventId, key, ready, start);
        Callable<Boolean> second = requeueAfterBarrier(eventId, key, ready, start);
        try {
            Future<Boolean> firstResult = pool.submit(first);
            Future<Boolean> secondResult = pool.submit(second);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(firstResult.get(10, TimeUnit.SECONDS)).isTrue();
            assertThat(secondResult.get(10, TimeUnit.SECONDS)).isTrue();
            assertThat(jdbc.queryForObject(
                    "SELECT COUNT(*) FROM paypal_webhook_retry_operator_audit WHERE idempotency_key = ?",
                    Integer.class, key)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
                jdbc.update("DELETE FROM paypal_webhook_retry WHERE event_id = ?", eventId);
        }
    }


    private Callable<Boolean> requeueAfterBarrier(
            String eventId, String key, CountDownLatch ready, CountDownLatch start) {
        return () -> {
            ready.countDown();
            start.await();
            try {
                webhookOperator.requeue(eventId, key, "race-operator", "concurrent review");
                return true;
            } catch (PaymentException conflict) {
                return false;
            }
        };
    }

    private void insertExhaustedRetry(String eventId) {
        jdbc.update("""
                INSERT INTO paypal_webhook_retry
                    (event_id, event_type, attempt_count, state, created_at, next_attempt_at, finished_at)
                VALUES (?, 'PAYMENT.CAPTURE.COMPLETED', 8, 'EXHAUSTED',
                    CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, eventId);
    }

    private void assertConflict(Runnable request) {
        assertThatThrownBy(request::run)
                .isInstanceOfSatisfying(PaymentException.class,
                        error -> assertThat(error.code()).isEqualTo(PaymentException.Code.CONFLICT));
    }


    private static WebhookRetryEvent retryEvent(PaymentWebhookEventResponse e) {
        return new WebhookRetryEvent(e.eventId(), e.eventType(), e.resourceId(), e.resourceStatus(),
                e.providerOrderId(), e.relatedCaptureId(), e.resourceAmount(), e.resourceCurrency());
    }

    private PaymentServiceImpl observedPaymentService(PaymentProvider provider, CountDownLatch webhookLockAttempted,
            AtomicReference<Thread> webhookLockThread) {
        OwnerLocks locks = new OwnerLocks();
        JdkIdGenerator ids = new JdkIdGenerator();
        TransactionTemplate transactions = new TransactionTemplate(transactionManager);
        Duration recoveryDelay = Duration.ofSeconds(30);
        PaymentRefunds refundWorkflow = new PaymentRefunds(paymentAttempts, paymentRefunds,
                paymentRecovery, transactions, provider, recoveryDelay, Duration.ofSeconds(2), Duration.ofSeconds(10),
                ids, Clock.systemUTC());
        PaymentWebhooks webhookProcessor = new PaymentWebhooks(locks, paymentAttempts,
                paymentRefunds, paymentWebhookEvents, paymentRecovery, providerAdjustments, transactions, provider, ids,
                Clock.systemUTC());
        return new ObservedPaymentService(paymentAttempts, paymentRecovery, transactionManager, provider,
                fxConversionService, locks, refundWorkflow, webhookProcessor, ids, publicBaseUrl,
                webhookLockAttempted, webhookLockThread);
    }

    private PaymentServiceImpl paymentService(PaymentProvider provider) {
        OwnerLocks locks = new OwnerLocks();
        JdkIdGenerator ids = new JdkIdGenerator();
        TransactionTemplate transactions = new TransactionTemplate(transactionManager);
        Duration recoveryDelay = Duration.ofSeconds(30);
        PaymentRefunds refundWorkflow = new PaymentRefunds(paymentAttempts, paymentRefunds,
                paymentRecovery, transactions, provider, recoveryDelay, Duration.ofSeconds(2), Duration.ofSeconds(10),
                ids, Clock.systemUTC());
        PaymentWebhooks webhookProcessor = new PaymentWebhooks(locks, paymentAttempts,
                paymentRefunds, paymentWebhookEvents, paymentRecovery, providerAdjustments, transactions, provider, ids,
                Clock.systemUTC());
        return new PaymentServiceImpl(paymentAttempts, paymentRecovery, transactionManager, provider,
                fxConversionService, locks, refundWorkflow, webhookProcessor, ids, Clock.systemUTC(), publicBaseUrl, recoveryDelay,
                Duration.ofMinutes(30), Duration.ofSeconds(2), Duration.ofSeconds(10));
    }
}

package com.atlas.payment;

import static org.assertj.core.api.Assertions.assertThat;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.atlas.order.dto.response.OrderViewResponse;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.admission.dto.response.AdmissionResponse;
import com.atlas.admission.dto.request.AdmissionRequest;
import com.atlas.admission.service.AdmissionService;
import com.atlas.admission.service.CampaignService;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.order.service.OrderService;
import com.atlas.payment.dto.response.PaymentProviderResponse;
import com.atlas.payment.dto.response.PaymentResponse;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.model.PaymentPhase;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.persistence.entity.PaymentAttempt;
import com.atlas.payment.provider.PaymentProvider;
import com.atlas.payment.repository.PaymentAttemptRepository;
import com.atlas.payment.repository.PaymentRecoveryRepository;
import com.atlas.payment.service.PaymentService;
import com.atlas.payment.service.impl.FxConversionService;
import com.atlas.payment.service.impl.PaymentServiceImpl.OwnerLocks;
import com.atlas.payment.service.impl.PaymentRefunds;
import com.atlas.payment.service.impl.PaymentServiceImpl;
import com.atlas.payment.service.impl.PaymentWebhooks;
import com.atlas.support.SharedPostgresContainer;
import java.time.Duration;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.JdkIdGenerator;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 같은 주문에 동시 결제 제출이 몰려도 결제 시도와 provider 호출이 1회인지 고정한다.
 *
 * <p>프로덕션 replica 가 2대 이상이면 {@code OwnerLocks}(JVM 전역 synchronized)가 두
 * 요청을 직렬화하지 못한다. 이 테스트는 그 상황에서 DB 가 최종 방어선으로 충분한지 확인한다.
 *
 * <p>주의: provider 호출 수는 <b>경로별</b>로 세야 한다. 이전에 {@code takeRequest} 로 큐 전체를
 * 세었더니 OAuth 토큰 요청까지 포함되어 "create-order 2회"로 잘못 읽혔다. 실제로는
 * create-order 1회 + token 1회였다. 이 테스트가 그 오독을 막는다.
 */
@Testcontainers
@SpringBootTest
@DirtiesContext
class CrossInstancePaymentRaceTest extends PayPalIntegrationTestSupport {
    @Container
    private static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create()
            .withDatabaseName("atlas");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        paypalTestProperties(registry);
        registry.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        registry.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
        registry.add("atlas.payment.recovery.worker.enabled", () -> "false");
        registry.add("atlas.payment.paypal.webhook-retry.worker.enabled", () -> "false");
    }

    @Autowired private OrderService orders;
    @Autowired private AdmissionService admission;
    @Autowired private CampaignService campaigns;
    @Autowired private SellerService sellers;
    @Autowired private ProductService products;

    @Autowired private PaymentProvider realProvider;
    @Autowired private PaymentService payments;
    @Autowired private PaymentAttemptRepository paymentAttempts;
    @Autowired private PaymentRecoveryRepository recovery;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private FxConversionService fxConversionService;
    @Autowired private PaymentRefunds refundWorkflow;
    @Autowired private PaymentWebhooks webhookProcessor;

    @Test
    void concurrentPaymentSubmissionCreatesOneAttemptAndOneProviderOrder() throws Exception {
        UUID orderId = createReservedOrder();
        int racers = 4;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<OrderViewResponse.Order>> futures = new ArrayList<>();
        try (var executor = Executors.newFixedThreadPool(racers)) {
            for (int index = 0; index < racers; index++) {
                Callable<OrderViewResponse.Order> task = () -> {
                    start.await();
                    return orders.submitPayment(orderId);
                };
                futures.add(executor.submit(task));
            }
            start.countDown();
            for (Future<OrderViewResponse.Order> future : futures) {
                assertThat(future.get(30, TimeUnit.SECONDS).orderId()).isEqualTo(orderId);
            }
        }

        // DB 는 attempt 를 주문당 1개로 제한한다(payment_attempt_order_id_unique).
        // 이 값이 1 이면 중복 상태 전이는 DB 가 막았다는 뜻이다.
        assertThat(jdbcAttemptCount(orderId)).isEqualTo(1);
        // provider 측 create-order 요청 수를 센다. 고정 request-id 로 접히면 중복 호출이
        // 상태를 바꾸지 않지만, 호출 자체는 늘어날 수 있다.
        Map<String, Integer> calls = providerCalls();
        int providerOrders = calls.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith("POST /v2/checkout/orders"))
                .mapToInt(entry -> entry.getValue()).sum();
        System.out.printf("RACE_ATTEMPTS orderId=%s attempts=%d calls=%s%n",
                orderId, jdbcAttemptCount(orderId), calls);
        int providerOrdersFinal = providerOrders;
        // fence 가 provider 호출을 1회로 접어야 한다. 2회 이상이면 동시 요청이 각각 provider 를
        // 호출한 것이고, replica 간 중복 호출이 실제로 발생한다는 뜻이다.
        assertThat(providerOrdersFinal)
                .as("provider create-order calls for one order under concurrency; calls=%s", calls)
                .isEqualTo(1);
    }

    @Test
    void separateInstanceLocksAllowOnlyOneCaptureCall() throws Exception {
        UUID orderId = createAuthorizedAttempt();

        CountDownLatch firstCallEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstCall = new CountDownLatch(1);
        AtomicInteger providerCalls = new AtomicInteger();
        PaymentProvider provider = mock(PaymentProvider.class);
        when(provider.providerCurrency()).thenReturn("KRW");
        when(provider.perform(any())).thenAnswer(invocation -> {
            if (providerCalls.incrementAndGet() == 1) {
                firstCallEntered.countDown();
                assertThat(releaseFirstCall.await(10, TimeUnit.SECONDS)).isTrue();
            }
            return new PaymentProviderResponse(PaymentProviderResponse.Outcome.CAPTURED,
                    null, null, "provider-capture-" + UUID.randomUUID(), null);
        });

        // JVM 사이의 메모리 분리를 위해 lock registry만 나누고 PostgreSQL과 provider는 공유한다.
        PaymentServiceImpl firstInstance = newPaymentService(provider);
        PaymentServiceImpl secondInstance = newPaymentService(provider);
        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<PaymentResponse> first = executor.submit(() -> firstInstance.reconcile(orderId, "first-capture"));
            boolean firstCallStarted = firstCallEntered.await(10, TimeUnit.SECONDS);
            assertThat(firstCallStarted).isTrue();

            secondInstance.reconcile(orderId, "second-capture");

            assertThat(providerCalls.get())
                    .as("a second JVM must not call the provider while the first phase claim is active")
                    .isEqualTo(1);
            releaseFirstCall.countDown();
            first.get(10, TimeUnit.SECONDS);
        } finally {
            releaseFirstCall.countDown();
        }
    }

    @Test
    void expiredProviderCallClaimCanBeReclaimed() {
        UUID orderId = createAuthorizedAttempt();
        PaymentAttempt attempt = paymentAttempts.findByOrderId(orderId).orElseThrow();
        attempt.setProviderCallClaim(UUID.randomUUID(), Instant.parse("2000-01-01T00:00:00Z"));
        paymentAttempts.saveAndFlush(attempt);

        AtomicInteger providerCalls = new AtomicInteger();
        PaymentProvider provider = mock(PaymentProvider.class);
        when(provider.providerCurrency()).thenReturn("KRW");
        when(provider.perform(any())).thenAnswer(invocation -> {
            providerCalls.incrementAndGet();
            return new PaymentProviderResponse(PaymentProviderResponse.Outcome.CAPTURED,
                    null, null, "provider-capture-" + UUID.randomUUID(), null);
        });

        PaymentResponse response = newPaymentService(provider).reconcile(orderId, "expired-claim-retry");

        assertThat(response.state()).isEqualTo(PaymentState.CAPTURED);
        assertThat(providerCalls.get()).isEqualTo(1);
        assertThat(paymentAttempts.findByOrderId(orderId).orElseThrow().getProviderCallClaimToken()).isNull();
    }

    @Test
    void activeClaimCoversLookupAuthorizeAndExpiryWithoutKeepingARowLock() throws Exception {
        PaymentResponse pending = pendingApproval();
        UUID attempt = pending.attemptId();
        jdbc.update("""
                UPDATE payment_attempt SET approval_expires_at = CURRENT_TIMESTAMP - INTERVAL '1 second'
                WHERE attempt_id = ?
                """, attempt);
        jdbc.update("""
                UPDATE payment_recovery_job SET lease_token = ?, lease_until = CURRENT_TIMESTAMP + INTERVAL '1 minute',
                      attempt_count = 3 WHERE payment_attempt_id = ?
                """, UUID.randomUUID(), attempt);
        var initial = recoveryBudget(attempt);
        ApprovalGate gate = gate(null);
        PaymentServiceImpl other = newPaymentService(realProvider);
        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<PaymentResponse> first = executor.submit(() -> complete(gate.service(), pending));
            try {
                gate.await();
                UUID token = token(attempt);
                assertThat(token).isNotNull();
                new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    assertThat(jdbc.queryForObject("""
                            SELECT attempt_id FROM payment_attempt WHERE attempt_id = ? FOR UPDATE NOWAIT
                            """, UUID.class, attempt)).isEqualTo(attempt);
                    status.setRollbackOnly();
                });
                assertThat(complete(other, pending).state()).isEqualTo(PaymentState.AUTHORIZATION_PENDING);
                assertThat(other.resolveExpiredApproval(attempt, "expiry-racing-return").state())
                        .isEqualTo(PaymentState.AUTHORIZATION_PENDING);
                assertThat(token(attempt)).isEqualTo(token);
                assertThat(recoveryBudget(attempt)).isEqualTo(initial);
                assertThat(providerCalls()).containsEntry("GET " + providerPath(pending), 1)
                        .containsEntry("POST " + providerPath(pending) + "/authorize", 1);
                assertThat(authorizationOrderIds().values()).containsExactly(pending.providerOrderId());
            } finally {
                gate.release();
            }
            assertThat(first.get(10, TimeUnit.SECONDS).state()).isEqualTo(PaymentState.AUTHORIZED);
        }
        assertThat(token(attempt)).isNull();
        orders.reconcilePayment(pending.orderId(), "capture-after-return");
        assertThat(payments.find(pending.orderId()).state()).isEqualTo(PaymentState.CAPTURED);
        Map<String, Integer> terminal = providerCalls();
        orders.completePaymentApproval(pending.orderId(), pending.providerOrderId());
        assertThat(providerCalls()).isEqualTo(terminal);
        assertThat(captureRequestCount()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_journal WHERE source_attempt_id = ?",
                Integer.class, attempt)).isEqualTo(1);
    }

    @Test
    void staleSuccessAndLateFailureCannotClearATakeoverOrRestartAnAuthorization() throws Exception {
        for (boolean failure : new boolean[] {false, true}) {
            PaymentResponse pending = pendingApproval();
            ApprovalGate first = gate(failure ? PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE : null);
            ApprovalGate takeover = gate(null);
            try (var executor = Executors.newFixedThreadPool(2)) {
                Future<PaymentResponse> stale = executor.submit(() -> complete(first.service(), pending));
                Future<PaymentResponse> current;
                try {
                    first.await();
                    UUID oldToken = token(pending.attemptId());
                    expireClaim(pending.attemptId());
                    queueOrderStatus("COMPLETED");
                    queueOrderAuthorizationStatus("CREATED");
                    queueOrderCaptureStatus("NONE");
                    current = executor.submit(() -> complete(takeover.service(), pending));
                    takeover.await();
                    UUID newToken = token(pending.attemptId());
                    assertThat(newToken).isNotNull().isNotEqualTo(oldToken);
                    first.release();
                    assertThat(stale.get(10, TimeUnit.SECONDS).state()).isEqualTo(PaymentState.UNKNOWN);
                    assertThat(token(pending.attemptId())).isEqualTo(newToken);
                } finally {
                    first.release();
                    takeover.release();
                }
                assertThat(current.get(10, TimeUnit.SECONDS).state()).isEqualTo(PaymentState.AUTHORIZED);
            }
            assertThat(token(pending.attemptId())).isNull();
            assertThat(providerCalls()).containsEntry("GET " + providerPath(pending), 2)
                    .containsEntry("POST " + providerPath(pending) + "/authorize", 1);
        }
    }

    @Test
    void lateUnreplacedProofSurvivesButConcurrentCancellationPreventsCapture() throws Exception {
        PaymentResponse pending = pendingApproval();
        ApprovalGate first = gate(null);
        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<PaymentResponse> response = executor.submit(() -> complete(first.service(), pending));
            try {
                first.await();
                new TransactionTemplate(transactionManager).executeWithoutResult(
                        status -> payments.prohibitNewOrderCapture(pending.orderId()));
                expireClaim(pending.attemptId());
            } finally {
                first.release();
            }
            assertThat(response.get(10, TimeUnit.SECONDS).state()).isEqualTo(PaymentState.AUTHORIZED);
        }
        assertThat(payments.reconcile(pending.orderId(), "capture-blocked").state())
                .isEqualTo(PaymentState.AUTHORIZED);
        assertThat(payments.voidAuthorization(pending.orderId(), "cancel-after-authorization").state())
                .isEqualTo(PaymentState.VOIDED);
        assertThat(captureRequestCount()).isZero();
    }

    @Test
    void invalidTokenFailsBeforeDispatchAndInvalidEvidenceReleasesOnlyItsOwnClaim() {
        PaymentResponse pending = pendingApproval();
        assertThatThrownBy(() -> payments.completeApproval(pending.orderId(), "other-order"))
                .isInstanceOfSatisfying(PaymentException.class,
                        error -> assertThat(error.code()).isEqualTo(PaymentException.Code.INVALID_REQUEST));
        assertThat(providerCalls()).doesNotContainKey("GET " + providerPath(pending));
        assertThat(token(pending.attemptId())).isNull();
        PaymentProvider invalid = mock(PaymentProvider.class, delegatesTo(realProvider));
        doAnswer(invocation -> {
            throw new PaymentException(PaymentException.Code.INVALID_REQUEST, "invalid order evidence");
        }).when(invalid).completeApproval(any(), any());
        var amounts = jdbc.queryForMap("SELECT provider_amount_minor, provider_currency FROM payment_attempt "
                + "WHERE attempt_id = ?", pending.attemptId());
        assertThatThrownBy(() -> complete(newPaymentService(invalid), pending))
                .isInstanceOf(PaymentException.class);
        assertThat(token(pending.attemptId())).isNull();
        assertThat(payments.find(pending.orderId()).state()).isEqualTo(PaymentState.UNKNOWN);
        assertThat(jdbc.queryForMap("SELECT provider_amount_minor, provider_currency FROM payment_attempt "
                + "WHERE attempt_id = ?", pending.attemptId())).isEqualTo(amounts);
    }

    @Test
    void failedResultTransactionRetainsTheOriginalClaimUntilALaterLookup() {
        PaymentResponse pending = pendingApproval();
        PaymentAttemptRepository broken = mock(PaymentAttemptRepository.class, delegatesTo(paymentAttempts));
        doAnswer(invocation -> {
            PaymentAttempt row = invocation.getArgument(0);
            if (row.getState() == PaymentState.AUTHORIZED) {
                throw new IllegalStateException("synthetic result rollback");
            }
            return paymentAttempts.save(row);
        }).when(broken).save(any(PaymentAttempt.class));

        assertThatThrownBy(() -> complete(newPaymentService(realProvider, broken), pending))
                .isInstanceOf(IllegalStateException.class).hasMessage("synthetic result rollback");
        assertThat(token(pending.attemptId())).isNotNull();
        assertThat(payments.find(pending.orderId()).state()).isEqualTo(PaymentState.AUTHORIZATION_PENDING);
        expireClaim(pending.attemptId());
        queueOrderStatus("COMPLETED");
        queueOrderAuthorizationStatus("CREATED");
        queueOrderCaptureStatus("NONE");
        assertThat(complete(payments, pending).state()).isEqualTo(PaymentState.AUTHORIZED);
        assertThat(providerCalls()).containsEntry("POST " + providerPath(pending) + "/authorize", 1);
    }

    private PaymentResponse pendingApproval() {
        UUID orderId = createReservedOrder();
        orders.submitPayment(orderId);
        PaymentResponse pending = payments.find(orderId);
        assertThat(pending.state()).isEqualTo(PaymentState.AUTHORIZATION_PENDING);
        return pending;
    }

    private static PaymentResponse complete(PaymentService service, PaymentResponse pending) {
        return service.completeApproval(pending.orderId(), pending.providerOrderId());
    }

    private static String providerPath(PaymentResponse pending) {
        return "/v2/checkout/orders/" + pending.providerOrderId();
    }

    private ApprovalGate gate(PaymentException.Code lateFailure) {
        CountDownLatch dispatched = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        PaymentProvider held = mock(PaymentProvider.class, delegatesTo(realProvider));
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            PaymentProviderResponse result = realProvider.completeApproval(
                    invocation.getArgument(0), invocation.getArgument(1));
            dispatched.countDown();
            assertThat(resume.await(20, TimeUnit.SECONDS)).isTrue();
            if (lateFailure != null) throw new PaymentException(lateFailure, "late provider failure");
            return result;
        }).when(held).completeApproval(any(), any());
        return new ApprovalGate(newPaymentService(held), dispatched, resume);
    }

    private record ApprovalGate(PaymentService service, CountDownLatch dispatched, CountDownLatch resume) {
        void await() throws InterruptedException {
            assertThat(dispatched.await(10, TimeUnit.SECONDS)).isTrue();
        }

        void release() {
            resume.countDown();
        }
    }

    private void expireClaim(UUID attemptId) {
        jdbc.update("""
                UPDATE payment_attempt SET provider_call_claim_until = clock_timestamp() - INTERVAL '1 second'
                WHERE attempt_id = ?
                """, attemptId);
    }

    private UUID token(UUID attemptId) {
        return jdbc.queryForObject("SELECT provider_call_claim_token FROM payment_attempt WHERE attempt_id = ?",
                UUID.class, attemptId);
    }

    private Map<String, Object> recoveryBudget(UUID attemptId) {
        return jdbc.queryForMap("""
                SELECT lease_token, lease_until, attempt_count, retry_window_started_at, available_at,
                       approval_expires_at, authorization_request_id
                FROM payment_recovery_job j JOIN payment_attempt a ON a.attempt_id = j.payment_attempt_id
                WHERE a.attempt_id = ?
                """, attemptId);
    }

    private UUID createAuthorizedAttempt() {
        UUID orderId = createReservedOrder();
        payments.prepareInitial(orderId, new BigDecimal("17200"));
        PaymentAttempt attempt = paymentAttempts.findByOrderId(orderId).orElseThrow();
        attempt.setState(PaymentState.AUTHORIZED);
        attempt.setPaymentPhase(PaymentPhase.CAPTURE);
        attempt.setAuthorizationActive(true);
        String providerId = attempt.getAttemptId().toString();
        attempt.setProviderOrderId("provider-order-" + providerId);
        attempt.setProviderAuthorizationId("provider-auth-" + providerId);
        paymentAttempts.saveAndFlush(attempt);
        return orderId;
    }

    private PaymentServiceImpl newPaymentService(PaymentProvider provider) {
        return newPaymentService(provider, paymentAttempts);
    }

    private PaymentServiceImpl newPaymentService(PaymentProvider provider, PaymentAttemptRepository attempts) {
        OwnerLocks instanceLocks = new OwnerLocks();
        return new PaymentServiceImpl(attempts, recovery, transactionManager, provider, fxConversionService,
                instanceLocks, refundWorkflow, webhookProcessor, new JdkIdGenerator(), Clock.systemUTC(),
                "http://127.0.0.1:8080", Duration.ofSeconds(30), Duration.ofMinutes(30),
                Duration.ofSeconds(2), Duration.ofSeconds(10));
    }

    private int jdbcAttemptCount(UUID orderId) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM payment_attempt WHERE order_id = ?", Integer.class, orderId);
        return count == null ? 0 : count;
    }

    @Autowired
    private JdbcTemplate jdbc;

    private UUID createReservedOrder() {
        UUID sellerId = sellers.createSeller().sellerId();
        String skuId = "race-" + UUID.randomUUID();
        var product = products.createProduct(sellerId, new ProductRequest.CreateProduct("Race product", null));
        products.registerSku(sellerId, product.productId(), new ProductRequest.RegisterSellerSku(skuId, 17_200, 10));
        admission.configureSellerSkuPolicy(new AdmissionRequest.ConfigureSellerSkuPolicy(sellerId, skuId, 5));
        AdmissionResponse.Campaign campaign = campaigns.open(campaigns.create(
                new AdmissionRequest.CreateCampaign(sellerId, skuId, Duration.ofMinutes(5))).campaignId());
        AdmissionResponse.QueueTicket ticket = admission.join(new AdmissionRequest.JoinQueue(campaign.campaignId(),
                campaign.skuId(), "race-buyer-" + UUID.randomUUID(), "race-key-" + UUID.randomUUID()));
        return orders.startCheckout(campaign.campaignId(), ticket.ticketId()).orderId();
    }
}

package com.atlas.payment.service.impl;

import com.atlas.payment.service.impl.PaymentServiceImpl.OwnerLocks;
import com.atlas.support.SharedPostgresContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.order.dto.request.OrderRequest;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.model.OrderState;
import com.atlas.order.service.CartCheckoutService;
import com.atlas.order.service.CartService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.payment.PayPalIntegrationTestSupport;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.persistence.projection.RefundedTotals;
import com.atlas.payment.repository.PaymentRefundRepository;
import com.atlas.payment.service.PaymentService;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 환불 합계 상한을 두 층으로 확인하고, 같은 키로 동시에 들어온 환불이 교착(40P01) 없이 끝나는지도 본다
 * (EXP-112 3b: 환불 작업 행을 한쪽은 UPDATE 뒤 FOR UPDATE, 다른 쪽은 FK 갱신의 FOR KEY SHARE 뒤 FOR UPDATE 로 올리다 서로를 기다렸다).
 *
 * <p>환불 합계 상한을 두 층으로 확인한다.
 *
 * <p>앱 층: 서로 다른 idempotency key 의 부분 환불 64개가 동시에 몰려도 환불 합계가 capture 의 원(KRW)과 PayPal 센트를 넘지
 * 않고, 마지막 잔액 환불로 정확히 캡처 금액에 닿는지 본다. {@link OwnerLocks}(JVM 전역)를 우회해 replica 가 여럿인
 * 운영 상황을 만들므로 정합성은 payment_attempt 행 잠금과 advisory lock(ADR-0133)만으로 지켜져야 한다. 기존
 * {@code ConcurrentRefundGuardTest}는 전액 환불 4개만 겨뤘고 부분 환불 센트 반올림(ADR-0030)은 순차 호출로만 확인했다.
 *
 * <p>DB 층: V40 지연 제약 트리거가 앱 잠금 없이도 capture 초과 환불을 거절하는지, DB 함수와 앱 저장소의 환불 합계 정의가
 * 같은지 본다. 잠금 없이 JDBC 로 환불 작업 행을 직접 넣는 트랜잭션들을 겨룬다.
 */
@Testcontainers
@SpringBootTest
@DirtiesContext
class RefundCapConcurrencyIntegrationTest extends PayPalIntegrationTestSupport {
    private static final int RACERS = 64;
    private static final int TRIALS = 10;

    @Container
    private static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create()
            .withDatabaseName("atlas");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "48");
        paypalTestProperties(registry);
        registry.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        registry.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
        registry.add("atlas.payment.recovery.worker.enabled", () -> "false");
        registry.add("atlas.payment.paypal.webhook-retry.worker.enabled", () -> "false");
        // 환불할 단위를 넉넉히 사려고 Buyer 예약 수량 상한(ADR-0113, 기본 50)을 넘는 수량을 담는다.
        registry.add("atlas.checkout-buyer-limit.reserved-units", () -> String.valueOf(Integer.MAX_VALUE));
    }

    @Autowired private PaymentService payments;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PaymentRefundRepository refunds;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private CartService carts;
    @Autowired private CartCheckoutService checkouts;
    @Autowired private CheckoutPaymentService checkoutPayments;
    @Autowired private OrderRefundService orderRefunds;
    @MockitoSpyBean private OwnerLocks ownerLocks;

    @BeforeEach
    void bypassJvmOwnerLock() {
        doAnswer(invocation -> {
            Supplier<?> action = invocation.getArgument(1);
            return action.get();
        }).when(ownerLocks).withLock(any(), any());
    }

    @Test
    void mixedAmountRacersNeverExceedCapturedWonOrCentsAndTheRemainderReachesTheCaptureExactly() throws Exception {
        long totalWon = 10_007;
        UUID orderId = UUID.randomUUID();
        UUID attemptId = capturePayment(orderId, totalWon);
        long captureCents = captureCents(attemptId);
        String captureId = captureId(attemptId);
        Random random = new Random(20261209L);
        List<Long> amounts = new ArrayList<>();
        for (int index = 0; index < RACERS; index++) {
            // 10원 단위로만 뽑는다. 10,007원은 10의 배수가 아니라 수락 합이 capture 와 정확히 같아질 수 없고, 도착 순서와 무관하게
            // 마지막 환불용 잔액(7원 이상)이 남는다. 아무 정수로 뽑으면 합이 10,007원에 닿는 순서에서 잔액 단정이 깨진다.
            amounts.add(50L + 10L * random.nextInt(146));
        }

        Race race = race(orderId, amounts);

        assertThat(race.acceptedWon()).as("accepted won").isLessThanOrEqualTo(totalWon);
        assertThat(race.otherFailures()).as("failures other than the cap rejection").isEmpty();
        assertThat(race.accepted()).as("some racers must be rejected by the cap").isLessThan(RACERS);
        assertThat(refundedCents(attemptId)).as("db cents").isLessThanOrEqualTo(captureCents);
        assertThat(refundedTotal(captureId)).as("PayPal stub cumulative total")
                .isEqualByComparingTo(BigDecimal.valueOf(refundedCents(attemptId), 2));

        long remainder = totalWon - race.acceptedWon();
        assertThat(remainder).isPositive();
        assertThat(refundedCents(attemptId)).as("racers leave the last cent for the final refund")
                .isLessThan(captureCents);
        payments.refundOrder(orderId, "drain-" + UUID.randomUUID(), remainder);
        assertThat(refundedWon(attemptId)).isEqualTo(totalWon);

        assertThat(refundedCents(attemptId)).as("sum of cents after the final refund").isEqualTo(captureCents);
        assertThat(refundedTotal(captureId)).isEqualByComparingTo(BigDecimal.valueOf(captureCents, 2));
        assertThatThrownBy(() -> payments.refundOrder(orderId, "after-full-" + UUID.randomUUID(), 1))
                .isInstanceOf(PaymentException.class);
    }

    @Test
    void perRefundRoundingWouldOvershootTheCaptureButCumulativeRoundingKeepsTheCentsSumExact() throws Exception {
        // 157원은 1332.4원/USD 에서 11.78센트다. 환불마다 반올림하면 12센트씩 63건 756센트가 되어 751센트 캡처를 넘는다.
        long totalWon = 10_007;
        UUID orderId = UUID.randomUUID();
        UUID attemptId = capturePayment(orderId, totalWon);
        long captureCents = captureCents(attemptId);
        assertThat(captureCents).isEqualTo(751);
        List<Long> amounts = new ArrayList<>();
        for (int index = 0; index < RACERS; index++) {
            amounts.add(157L);
        }

        Race race = race(orderId, amounts);

        assertThat(race.otherFailures()).isEmpty();
        assertThat(race.accepted()).isEqualTo(63);
        assertThat(race.acceptedWon()).isEqualTo(63 * 157L);
        assertThat(refundedCents(attemptId)).isEqualTo(
                Math.round(63 * 157L / 1332.4 * 100));
        payments.refundOrder(orderId, "drain-" + UUID.randomUUID(), totalWon - race.acceptedWon());
        assertThat(refundedCents(attemptId)).isEqualTo(captureCents);
        assertThat(refundedTotal(captureId(attemptId))).isEqualByComparingTo("7.51");
    }

    /**
     * 10,007원 capture 는 751센트다. 누적 10,000원을 센트로 반올림해도 751센트(7.505 → 7.51)라서, 누적 반올림이 마지막 센트를
     * 먼저 가져가면 남은 7원을 환불할 센트가 0이 되어 구매자가 7원을 돌려받지 못했다. 앞선 환불은 마지막 센트를 남겨 둬야 한다.
     */
    @Test
    void lastSubCentWonOfACaptureStaysRefundableAfterTheRestIsRefunded() {
        UUID orderId = UUID.randomUUID();
        UUID attemptId = capturePayment(orderId, 10_007);
        assertThat(captureCents(attemptId)).isEqualTo(751);

        payments.refundOrder(orderId, "all-but-seven", 10_000);
        assertThat(refundedCents(attemptId)).as("an early refund leaves the last cent").isEqualTo(750);
        // 남은 7원은 한 번에 받아야 한다. 마지막 센트는 원화 전액에 닿는 환불만 가져가므로 3원만 먼저 환불하면 0센트라 거절된다.
        assertThatThrownBy(() -> payments.refundOrder(orderId, "last-three", 3))
                .isInstanceOf(PaymentException.class).hasMessageContaining("below the PayPal minimum");
        payments.refundOrder(orderId, "last-seven", 7);

        assertThat(refundedWon(attemptId)).isEqualTo(10_007);
        assertThat(refundedCents(attemptId)).isEqualTo(751);
        assertThat(refundedTotal(captureId(attemptId))).isEqualByComparingTo("7.51");
    }

    @Test
    void concurrentRefundsWithTheSameKeyDoNotDeadlock() throws Exception {
        UUID sellerId = sellers.createSeller().sellerId();
        var product = products.createProduct(sellerId, new ProductRequest.CreateProduct("refund lock product", null));
        String skuId = "lock-sku-" + UUID.randomUUID();
        products.registerSku(sellerId, product.productId(), new ProductRequest.RegisterSellerSku(skuId, 1000L, 20_000_000));
        String buyerRef = "lock-buyer-" + UUID.randomUUID();
        carts.setItemQuantity(sellerId, buyerRef, skuId, TRIALS + 50);
        CheckoutResponse checkout = checkouts.checkout(buyerRef, "lock-checkout-" + UUID.randomUUID());
        UUID orderId = checkout.orders().get(0).orderId();
        UUID itemId = jdbc.queryForObject("SELECT order_item_id FROM order_item WHERE order_id = ?", UUID.class, orderId);
        CheckoutResponse pending = checkoutPayments.submit(checkout.checkoutId());
        CheckoutResponse paid = checkoutPayments.completeApproval(checkout.checkoutId(),
                approvalToken(pending.paymentApprovalUrl()));
        assertThat(paid.orders().get(0).state()).isEqualTo(OrderState.PAID);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<String> failures = new ArrayList<>();
        try {
            for (int trial = 0; trial < TRIALS; trial++) {
                String key = "lock-refund-" + trial;
                CyclicBarrier barrier = new CyclicBarrier(2);
                List<Future<Void>> calls = new ArrayList<>();
                for (int caller = 0; caller < 2; caller++) {
                    calls.add(pool.submit(() -> {
                        barrier.await(30, TimeUnit.SECONDS);
                        orderRefunds.refund(new OrderRequest.Refund(sellerId, orderId, key,
                                List.of(new OrderRequest.Refund.Item(itemId, 1))));
                        return null;
                    }));
                }
                for (Future<Void> call : calls) {
                    try {
                        call.get(120, TimeUnit.SECONDS);
                    } catch (Exception exception) {
                        failures.add("trial " + trial + ": " + sqlState(exception));
                    }
                }
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(failures).as("같은 키 동시 환불 %d회 중 실패", TRIALS).isEmpty();
        Integer recorded = jdbc.queryForObject("""
                SELECT count(*) FROM order_refund_request
                WHERE order_id = ? AND refund_status IN ('PARTIALLY_RECORDED', 'FULLY_RECORDED')
                """, Integer.class, orderId);
        assertThat(recorded).as("동시 요청 trial마다 환불 기록 1건").isEqualTo(TRIALS);
    }

    private Race race(UUID orderId, List<Long> amounts) throws Exception {
        CountDownLatch ready = new CountDownLatch(amounts.size());
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Object>> futures = new ArrayList<>();
        try (var executor = Executors.newFixedThreadPool(amounts.size())) {
            for (int index = 0; index < amounts.size(); index++) {
                long amount = amounts.get(index);
                String key = "partial-" + index + "-" + UUID.randomUUID();
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    try {
                        return payments.refundOrder(orderId, key, amount);
                    } catch (RuntimeException rejected) {
                        return rejected;
                    }
                }));
            }
            assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            long acceptedWon = 0;
            int accepted = 0;
            List<String> otherFailures = new ArrayList<>();
            for (int index = 0; index < futures.size(); index++) {
                Object result = futures.get(index).get(120, TimeUnit.SECONDS);
                if (result instanceof PaymentException rejected
                        && rejected.getMessage().contains("Refund exceeds the captured payment amount")) {
                    continue;
                }
                if (result instanceof RuntimeException failure) {
                    otherFailures.add(failure.toString());
                    continue;
                }
                accepted++;
                acceptedWon += amounts.get(index);
            }
            System.out.printf("PARTIAL_REFUND racers=%d accepted=%d accepted_won=%d other_failures=%d%n",
                    amounts.size(), accepted, acceptedWon, otherFailures.size());
            return new Race(accepted, acceptedWon, otherFailures);
        }
    }

    private long refundedWon(UUID attemptId) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(amount_won), 0) FROM payment_refund_operation
                WHERE attempt_id = ? AND refund_state <> 'FAILED'
                """, Long.class, attemptId);
    }

    private long refundedCents(UUID attemptId) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(provider_amount_minor), 0) FROM payment_refund_operation
                WHERE attempt_id = ? AND refund_state <> 'FAILED'
                """, Long.class, attemptId);
    }

    private long captureCents(UUID attemptId) {
        return jdbc.queryForObject("SELECT provider_amount_minor FROM payment_attempt WHERE attempt_id = ?",
                Long.class, attemptId);
    }

    private String captureId(UUID attemptId) {
        return jdbc.queryForObject("SELECT provider_capture_id FROM payment_attempt WHERE attempt_id = ?",
                String.class, attemptId);
    }

    private UUID capturePayment(UUID orderId, long amountWon) {
        var pending = payments.submitInitial(orderId, BigDecimal.valueOf(amountWon));
        var authorized = payments.completeApproval(orderId, pending.providerOrderId());
        assertThat(authorized.state().name()).isEqualTo("AUTHORIZED");
        var captured = payments.reconcile(orderId, "capture-" + orderId);
        assertThat(captured.state().name()).isEqualTo("CAPTURED");
        return captured.attemptId();
    }

    private record Race(int accepted, long acceptedWon, List<String> otherFailures) { }

    @Test
    void twoLockFreeWritersCannotBothCommitRefundsThatTogetherExceedTheCapture() throws Exception {
        UUID attemptId = capturePayment(UUID.randomUUID(), 10_007);
        int racers = 8;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> outcomes = new ArrayList<>();
        try (var executor = Executors.newFixedThreadPool(racers)) {
            for (int index = 0; index < racers; index++) {
                int slot = index;
                outcomes.add(executor.submit(() -> {
                    start.await();
                    try {
                        new TransactionTemplate(transactions).executeWithoutResult(status -> insertOperation(
                                attemptId, "lock-free-" + slot, 3_000, 225));
                        return "COMMITTED";
                    } catch (RuntimeException failure) {
                        return sqlState(failure);
                    }
                }));
            }
            start.countDown();
            List<String> results = new ArrayList<>();
            for (Future<String> outcome : outcomes) {
                results.add(outcome.get(60, TimeUnit.SECONDS));
            }
            // 3,000원 x 3 = 9,000원은 들어가고 4번째(12,000원)부터는 capture 10,007원을 넘는다.
            assertThat(results.stream().filter("COMMITTED"::equals).count()).as("outcomes %s", results).isEqualTo(3);
            assertThat(results.stream().filter("23000"::equals).count()).as("outcomes %s", results)
                    .isEqualTo(racers - 3);
        }
        assertThat(jdbc.queryForObject("SELECT COALESCE(SUM(amount_won), 0) FROM payment_refund_operation "
                + "WHERE attempt_id = ?", Long.class, attemptId)).isEqualTo(9_000L);
    }

    @Test
    void providerAdjustmentThatExceedsTheRemainingCaptureIsRejectedAtCommit() {
        UUID attemptId = capturePayment(UUID.randomUUID(), 10_007);
        insertOperationCommitted(attemptId, "ours", 6_000, 450);

        assertThatThrownBy(() -> insertAdjustment(attemptId, "REFUND", "POSTING", 4_100, 308))
                .rootCause().hasMessageContaining("payment_refund_exceeds_capture");
        insertAdjustment(attemptId, "REFUND", "POSTING", 4_007, 301);
        assertThat(refunds.refundedTotalsForAttempt(attemptId)).isEqualTo(new RefundedTotals(751, 10_007));
        // 분쟁은 HOLD 로 들어가는 동안 합계에 들어가지 않고, 차감 확정(POSTING)으로 올라갈 때 검사된다.
        UUID second = capturePayment(UUID.randomUUID(), 10_007);
        insertAdjustment(second, "DISPUTE", "HOLD", 10_007, 751);
        insertOperationCommitted(second, "ours-2", 6_000, 450);
        assertThatThrownBy(() -> jdbc.update(
                "UPDATE payment_provider_adjustment SET status = 'POSTING' WHERE attempt_id = ? AND kind = 'DISPUTE'",
                second)).rootCause().hasMessageContaining("payment_refund_exceeds_capture");
    }

    @Test
    void databaseFunctionAndRepositoryAgreeOnEveryKindAndStateOfRefundRow() {
        long seed = 20261209L;
        Random random = new Random(seed);
        String[] kinds = {"REFUND", "REVERSAL", "DISPUTE", "CREDIT_BACK"};
        String[] adjustmentStates = {"POSTING", "POSTED", "HOLD", "CLOSED", "REVIEW"};
        String[] operationStates = {"PENDING", "UNKNOWN", "COMPLETED", "FAILED"};
        int checked = 0;
        for (int round = 0; round < 6; round++) {
            UUID attemptId = capturePayment(UUID.randomUUID(), 100_000);
            // 트리거는 이 시험이 만드는 임의 조합을 거절하므로 이 트랜잭션에서만 끈다.
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                jdbc.execute("SET LOCAL session_replication_role = replica");
                int rows = 1 + random.nextInt(8);
                for (int row = 0; row < rows; row++) {
                    long won = 100 + random.nextInt(900);
                    long minor = 1 + random.nextInt(70);
                    if (random.nextBoolean()) {
                        insertOperationRow(attemptId, "agree-" + UUID.randomUUID(), won, minor,
                                operationStates[random.nextInt(operationStates.length)]);
                    } else {
                        String kind = kinds[random.nextInt(kinds.length)];
                        String state = adjustmentStates[random.nextInt(adjustmentStates.length)];
                        if ("DISPUTE".equals(kind) || !List.of("HOLD", "CLOSED").contains(state)) {
                            insertAdjustmentRow(attemptId, kind, state, won, minor, "agree-" + UUID.randomUUID());
                        }
                    }
                }
                RefundedTotals fromRepository = refunds.refundedTotalsForAttempt(attemptId);
                var fromFunction = jdbc.queryForMap(
                        "SELECT amount_won, provider_amount_minor FROM payment_attempt_refunded(?)", attemptId);
                assertThat(fromFunction.get("amount_won")).isEqualTo(fromRepository.amountWon());
                assertThat(fromFunction.get("provider_amount_minor")).isEqualTo(fromRepository.providerAmountMinor());
                status.setRollbackOnly();
            });
            checked++;
        }
        assertThat(checked).isEqualTo(6);
    }

    private void insertOperationCommitted(UUID attemptId, String key, long won, long minor) {
        new TransactionTemplate(transactions).executeWithoutResult(status ->
                insertOperation(attemptId, key, won, minor));
    }

    private void insertOperation(UUID attemptId, String key, long won, long minor) {
        insertOperationRow(attemptId, key, won, minor, "COMPLETED");
    }

    private void insertOperationRow(UUID attemptId, String key, long won, long minor, String state) {
        jdbc.update("""
                INSERT INTO payment_refund_operation (refund_operation_id, attempt_id, capture_id, idempotency_key,
                    amount_won, currency, provider_request_id, refund_state, created_at, updated_at,
                    provider_amount_minor, provider_currency)
                VALUES (?, ?, 'capture', ?, ?, 'KRW', ?, ?, now(), now(), ?, 'USD')
                """, UUID.randomUUID(), attemptId, key, won, UUID.randomUUID(), state, minor);
    }

    private void insertAdjustment(UUID attemptId, String kind, String state, long won, long minor) {
        insertAdjustmentRow(attemptId, kind, state, won, minor, "res-" + UUID.randomUUID());
    }

    private void insertAdjustmentRow(UUID attemptId, String kind, String state, long won, long minor,
            String resourceId) {
        String creditedAdjustment = null;
        if ("CREDIT_BACK".equals(kind)) {
            // 재입금은 되돌릴 역전 행을 가리킨다. 역전 행(POSTED)을 먼저 만든다.
            creditedAdjustment = UUID.randomUUID().toString();
            jdbc.update("""
                    INSERT INTO payment_provider_adjustment (adjustment_id, kind, provider_resource_id, attempt_id,
                        provider_amount_minor, provider_currency, amount_won, status, first_event_id, last_event_id,
                        created_at, updated_at)
                    VALUES (?::uuid, 'REVERSAL', ?, ?, ?, 'USD', ?, 'POSTED', 'e', 'e', now(), now())
                    """, creditedAdjustment, "rev-" + UUID.randomUUID(), attemptId,
                    minor, won);
        }
        jdbc.update("""
                INSERT INTO payment_provider_adjustment (adjustment_id, kind, provider_resource_id, attempt_id,
                    provider_amount_minor, provider_currency, amount_won, status, review_reason, credited_adjustment_id,
                    first_event_id, last_event_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, 'USD', ?, ?, ?, ?::uuid, 'e', 'e', now(), now())
                """, UUID.randomUUID(), kind, resourceId, attemptId, minor, won, state,
                "REVIEW".equals(state) ? "needs-review" : null, creditedAdjustment);
    }

    private static String sqlState(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getSQLState() != null) return sql.getSQLState();
        }
        return failure.getClass().getSimpleName();
    }
}

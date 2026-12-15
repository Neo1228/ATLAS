package com.atlas.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.atlas.account.dto.request.AccountRequest;
import com.atlas.account.dto.response.AccountResponse;
import com.atlas.account.repository.AccountRepository;
import com.atlas.account.service.AccountService;
import com.atlas.application.service.PayPalWebhookService;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.order.dto.request.OrderRequest;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.dto.response.OrderViewResponse;
import com.atlas.order.dto.response.RefundResponse;
import com.atlas.order.model.OrderRefundPaymentStatus;
import com.atlas.order.model.OrderState;
import com.atlas.order.service.CartCheckoutService;
import com.atlas.order.service.CartService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.payment.dto.request.PaymentWebhookSignatureRequest;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.model.PaymentRefundState;
import com.atlas.payment.service.PaymentService;
import com.atlas.support.SharedPostgresContainer;
import com.bastiaanjansen.otp.TOTPGenerator;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/**
 * 첫 요청 뒤 30일이 지나 PayPal에 다시 보내지 않는 결과 불명 환불(ADR-0108)을 운영자가 PayPal 확인 결과로 닫는 경로를
 * 실제 PostgreSQL(V7 원장 균형·append-only 트리거 포함)과 지급 운영자 인증 경계(account JWT + MFA)로 확인한다.
 */
@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
class ExpiredRefundOperatorIntegrationTest extends PayPalIntegrationTestSupport {
    private static final String PASSWORD = "long-enough-password-123";
    private static final String NOT_FOUND = "{\"outcome\":\"FAILED\",\"providerRefundNotFound\":true}";
    /** 경합 회차. 한 회차가 주문·결제·환불을 새로 만든다. */
    private static final int RACE_ROUNDS = 50;
    /** PostgreSQL {@code lock_not_available}: {@code NOWAIT} 잠금이 다른 트랜잭션의 잠금에 걸렸다. */
    private static final String LOCK_NOT_AVAILABLE = "55P03";
    private static final PaymentWebhookSignatureRequest SIGNATURE = new PaymentWebhookSignatureRequest(
            "SHA256withRSA", "https://local.test/cert", "tx-refund-race", "signature-local",
            "2026-11-29T00:00:00Z");

    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create()
            .withDatabaseName("atlas")
            .withUsername("atlas")
            .withPassword("atlas");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        paypalTestProperties(registry);
        registry.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        registry.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
        registry.add("atlas.payment.recovery.worker.enabled", () -> "false");
        registry.add("atlas.payment.paypal.payouts.enabled", () -> "true");
        registry.add("atlas.payment.paypal.payouts.recipient-encryption-key",
                () -> Base64.getEncoder().encodeToString(new byte[32]));
        registry.add("atlas.settlement.payout.operator.enabled", () -> "true");
        registry.add("atlas.account.mfa.encryption-key", () -> Base64.getEncoder().encodeToString(new byte[32]));
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AccountService accountService;
    @Autowired private AccountRepository accounts;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private CartService carts;
    @Autowired private CartCheckoutService checkouts;
    @Autowired private CheckoutPaymentService checkoutPayments;
    @Autowired private OrderRefundService refunds;
    @Autowired private PaymentService payments;

    @Autowired private PayPalWebhookService webhooks;

    private final AtomicInteger origins = new AtomicInteger();

    @Test
    void completedResolutionPostsTheRefundOnceAndClosesTheReviewJob() throws Exception {
        Paid paid = paidOrder(10_000);
        Stuck stuck = stuckRefund(paid, "stuck-completed");
        String paypalRefundId = stubRefundIdForRequest(stuck.providerRequestId());
        long before = sellerHeldWon(paid.sellerId());
        Operator operator = operator();

        MockHttpServletResponse first = resolve(operator, stuck, completed(paypalRefundId));
        assertThat(first.getStatus()).isEqualTo(200);
        assertThat(field(first, "paymentStatus")).isEqualTo("COMPLETED");
        assertThat(resolve(operator, stuck, completed(paypalRefundId)).getStatus()).as("같은 확정의 재요청").isEqualTo(200);
        assertThat(resolve(operator, stuck, NOT_FOUND).getStatus()).as("이미 닫은 환불을 다른 결과로").isEqualTo(409);

        assertThat(refundJournals(stuck.refundId())).isEqualTo(1);
        assertThat(sellerHeldWon(paid.sellerId())).isEqualTo(before - stuck.amountWon());
        assertThat(jobStatus(stuck)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForList("""
                SELECT actor, payload->>'outcome' AS outcome, payload->>'evidence' AS evidence
                FROM domain_audit_event
                WHERE aggregate_type = 'payment_refund_operation' AND aggregate_id = ?
                """, stuck.operationId().toString()))
                .containsExactly(Map.of("actor", operator.accountId().toString(), "outcome", "COMPLETED",
                        "evidence", paypalRefundId));
    }

    @Test
    void notFoundResolutionReleasesTheReservationWithoutPosting() throws Exception {
        Paid paid = paidOrder(10_000);
        Stuck stuck = stuckRefund(paid, "stuck-failed");
        long before = sellerHeldWon(paid.sellerId());

        MockHttpServletResponse response = resolve(operator(), stuck, NOT_FOUND);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(field(response, "paymentStatus")).isEqualTo("FAILED");
        assertThat(refundJournals(stuck.refundId())).isZero();
        assertThat(sellerHeldWon(paid.sellerId())).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT status FROM settlement_refund_reservation WHERE refund_id = ?",
                String.class, stuck.refundId())).isEqualTo("RELEASED");
        assertThat(jdbc.queryForObject("SELECT payment_refund_status FROM order_refund_request WHERE refund_id = ?",
                String.class, stuck.refundId())).isEqualTo("FAILED");
        assertThat(jobStatus(stuck)).isEqualTo("COMPLETED");
    }

    @Test
    void onlyExpiredRefundsWithConsistentUnusedEvidenceCanBeResolved() throws Exception {
        Operator operator = operator();
        Stuck young = unknownRefund(paidOrder(10_000), "young");
        assertThat(resolve(operator, young, NOT_FOUND).getStatus()).as("재전송 기한 안의 환불").isEqualTo(409);

        Stuck stuck = stuckRefund(paidOrder(10_000), "evidence");
        assertThat(resolve(operator, stuck, "{\"outcome\":\"COMPLETED\"}").getStatus()).as("증거 없음").isEqualTo(400);
        assertThat(resolve(operator, stuck, "{\"outcome\":\"COMPLETED\",\"providerRefundNotFound\":true}").getStatus())
                .as("완료에 refund id 없음").isEqualTo(400);
        assertThat(resolve(operator, stuck, "{\"outcome\":\"FAILED\",\"providerRefundId\":\"REFUND-1\"}").getStatus())
                .as("실패에 refund id").isEqualTo(400);

        // PayPal 쪽 환불로 이미 원장에 들어간 id(같은 id 공간의 역전 포함)와 다른 우리 환불이 받은 id.
        String providerOriginated = "DASH-" + UUID.randomUUID();
        jdbc.update("""
                INSERT INTO payment_provider_adjustment(adjustment_id, kind, provider_resource_id, status, review_reason,
                    first_event_id, last_event_id, created_at, updated_at)
                VALUES (?, 'REFUND', ?, 'REVIEW', 'MULTI_SELLER_CAPTURE', 'WH-1', 'WH-1', now(), now())
                """, UUID.randomUUID(), providerOriginated);
        assertThat(resolve(operator, stuck, completed(providerOriginated)).getStatus()).isEqualTo(409);
        String ours = completedRefundId(paidOrder(10_000));
        assertThat(resolve(operator, stuck, completed(ours)).getStatus()).isEqualTo(409);

        assertThat(jdbc.queryForObject("SELECT refund_state FROM payment_refund_operation WHERE refund_operation_id = ?",
                String.class, stuck.operationId())).isEqualTo("UNKNOWN");
        assertThat(refundJournals(stuck.refundId())).isZero();
    }

    @Test
    void resolutionRequiresAnMfaOperatorSession() throws Exception {
        Stuck stuck = stuckRefund(paidOrder(10_000), "auth");
        assertThat(mockMvc.perform(post(path(stuck)).contentType(MediaType.APPLICATION_JSON).content(NOT_FOUND))
                .andReturn().getResponse().getStatus()).isEqualTo(401);

        UUID withoutMfa = newAccount();
        grant(withoutMfa);
        assertThat(resolve(session(withoutMfa), stuck, NOT_FOUND).getStatus()).as("MFA 없는 운영자 세션").isEqualTo(403);
        assertThat(jdbc.queryForObject("SELECT refund_state FROM payment_refund_operation WHERE refund_operation_id = ?",
                String.class, stuck.operationId())).isEqualTo("UNKNOWN");

        // 역전 재입금(ADR-0116)도 같은 지급 운영자 경계(계정 JWT + MFA) 안에 있다.
        String creditBack = "/api/internal/payment/provider-adjustments/" + UUID.randomUUID() + "/credit-back";
        String evidence = "{\"providerTransactionId\":\"CB-1\"}";
        assertThat(mockMvc.perform(post(creditBack).contentType(MediaType.APPLICATION_JSON).content(evidence))
                .andReturn().getResponse().getStatus()).as("역전 재입금 무인증").isEqualTo(401);
        assertThat(mockMvc.perform(post(creditBack).header("Authorization", "Bearer " + session(withoutMfa).token())
                .contentType(MediaType.APPLICATION_JSON).content(evidence))
                .andReturn().getResponse().getStatus()).as("역전 재입금 MFA 없는 운영자 세션").isEqualTo(403);
    }

    /**
     * 운영자 종료와 같은 환불의 웹훅은 환불 작업 행에서 줄을 선다(ADR-0116 2절). 시험이 그 행을 따로 연 연결로 먼저 잠가
     * 두 경로를 정해진 순서로 세운다. refund id 를 모르는 환불에 운영자가 먼저 서면 웹훅은 운영자가 저장한 id 로 짝을 찾고
     * PayPal 쪽 환불로 한 번 더 빼지 않는다. id 를 아는 환불에 웹훅이 먼저 서면 운영자는 이미 닫힌 환불이라 409 다.
     */
    @Test
    void operatorResolutionAndRefundWebhookQueueOnTheRefundOperationRow() throws Exception {
        Operator operator = operator();
        ExecutorService racers = Executors.newFixedThreadPool(2);
        try {
            Paid unknownPaid = paidOrder(10_000);
            Stuck unknown = stuckRefund(unknownPaid, "queue-operator-first");
            String unknownRefundId = stubRefundIdForRequest(unknown.providerRequestId());
            long unknownBefore = sellerHeldWon(unknownPaid.sellerId());
            try (RowLock row = new RowLock("payment_refund_operation", "refund_operation_id", unknown.operationId())) {
                Future<Integer> operatorCall = racers.submit(() ->
                        resolve(operator, unknown, completed(unknownRefundId)).getStatus());
                row.awaitQueued(1, "운영자 종료", operatorCall);
                assertThat(refundState(unknown)).as("운영자는 환불 작업 행을 쥔 뒤에 판단한다").isEqualTo("UNKNOWN");
                Future<Boolean> webhookCall = racers.submit(() -> sendRefundWebhook(unknown, unknownRefundId));
                row.awaitQueued(2, "같은 capture 의 id 미저장 환불을 가리키는 웹훅", operatorCall, webhookCall);
                row.release();
                assertThat(operatorCall.get(60, TimeUnit.SECONDS)).isEqualTo(200);
                assertThat(webhookCall.get(60, TimeUnit.SECONDS)).isTrue();
            }
            assertPostedOnce(unknownPaid, unknown, unknownBefore, unknownRefundId, "운영자 먼저");

            Paid knownPaid = paidOrder(10_000);
            Stuck known = stuckRefund(knownPaid, "queue-webhook-first");
            String knownRefundId = stubRefundIdForRequest(known.providerRequestId());
            storeRefundId(known, knownRefundId);
            long knownBefore = sellerHeldWon(knownPaid.sellerId());
            try (RowLock row = new RowLock("payment_refund_operation", "refund_operation_id", known.operationId())) {
                Future<Boolean> webhookCall = racers.submit(() -> sendRefundWebhook(known, knownRefundId));
                row.awaitQueued(1, "웹훅", webhookCall);
                Future<Integer> operatorCall = racers.submit(() ->
                        resolve(operator, known, completed(knownRefundId)).getStatus());
                row.awaitQueued(2, "운영자 종료", webhookCall, operatorCall);
                row.release();
                assertThat(webhookCall.get(60, TimeUnit.SECONDS)).isTrue();
                assertThat(operatorCall.get(60, TimeUnit.SECONDS)).as("웹훅이 먼저 닫은 환불").isEqualTo(409);
            }
            assertThat(operatorResolutions(known)).as("운영자가 닫지 않은 환불의 운영자 종료 감사 행").isZero();
            assertPostedOnce(knownPaid, known, knownBefore, knownRefundId, "웹훅 먼저");
        } finally {
            racers.shutdownNow();
        }
    }

    /**
     * 주문 계층 반영(운영자 종료 2단계, 복구 worker)은 환불 작업 행을 쥔 뒤에 주문 환불 요청 행을 잠근다. 반대 순서면 같은
     * 환불의 웹훅(환불 작업 행 → 주문 환불 요청 행)과 서로의 행을 기다려 교착(40P01)이 되고 운영자는 503 을 받는다(CI 재현,
     * ADR-0116 2절). 시험이 주문 환불 요청 행을 먼저 잠가 반영을 그 앞에 세우고, 그동안 반영이 환불 작업 행을 쥐고 있는지 본다.
     */
    @Test
    void refundApplicationHoldsTheRefundOperationRowBeforeTheRefundRequestRow() throws Exception {
        Paid paid = paidOrder(10_000);
        Stuck stuck = stuckRefund(paid, "apply-order");
        String paypalRefundId = stubRefundIdForRequest(stuck.providerRequestId());
        long before = sellerHeldWon(paid.sellerId());
        // 운영자 종료의 결제 단계만 커밋한 상태: 작업 COMPLETED·APPLY 대기, 원장 반영 전. CI 교착이 난 시점이다.
        payments.resolveExpiredRefund(stuck.operationId(), PaymentRefundState.COMPLETED, paypalRefundId,
                "integration-test-operator");
        assertThatThrownBy(() -> payments.resolveExpiredRefund(stuck.operationId(), PaymentRefundState.COMPLETED,
                paypalRefundId, "another-operator"))
                .as("같은 결과·증거, 다른 운영자").isInstanceOfSatisfying(PaymentException.class,
                        conflict -> assertThat(conflict.code()).isEqualTo(PaymentException.Code.CONFLICT));
        ExecutorService racers = Executors.newFixedThreadPool(2);
        try (RowLock request = new RowLock("order_refund_request", "refund_id", stuck.refundId())) {
            Future<RefundResponse.Refund> application = racers.submit(() ->
                    refunds.reconcilePayPalRefund(stuck.operationId()));
            request.awaitQueued(1, "주문 계층 반영", application);
            assertThat(lockedElsewhere("payment_refund_operation", "refund_operation_id", stuck.operationId()))
                    .as("주문 환불 요청 행을 기다리는 반영이 환불 작업 행을 쥐고 있다(환불 작업 → 주문 환불 요청)").isTrue();
            Future<Boolean> webhookCall = racers.submit(() -> sendRefundWebhook(stuck, paypalRefundId));
            request.awaitQueued(2, "환불 작업 행에서 반영 뒤에 서는 웹훅", application, webhookCall);
            request.release();
            assertThat(application.get(60, TimeUnit.SECONDS).paymentStatus())
                    .isEqualTo(OrderRefundPaymentStatus.COMPLETED);
            assertThat(webhookCall.get(60, TimeUnit.SECONDS)).isTrue();
        } finally {
            racers.shutdownNow();
        }
        assertPostedOnce(paid, stuck, before, paypalRefundId, "반영 먼저");
    }

    /**
     * 위 두 시험이 순서를 고정한 경합을 latch 동시 출발로 섞어 본다(보조 확인). 응답을 잃어 refund id 를 모르는 환불(짝수
     * 회차)과 id 는 받았지만 결과를 모르는 환불(홀수 회차)을 번갈아 쓴다. 웹훅이 재시도로 돌아간 회차는 재시도 대기열처럼
     * 한 번 더 보낸다.
     */
    @Test
    void operatorResolutionAndRefundWebhookRacingOnOneRefundPostOnceAndEndInOneState() throws Exception {
        Operator operator = operator();
        ExecutorService racers = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < RACE_ROUNDS; round++) {
                Paid paid = paidOrder(10_000);
                Stuck stuck = stuckRefund(paid, "race-" + round);
                String paypalRefundId = stubRefundIdForRequest(stuck.providerRequestId());
                if (round % 2 == 1) storeRefundId(stuck, paypalRefundId);
                long before = sellerHeldWon(paid.sellerId());
                CountDownLatch start = new CountDownLatch(1);
                Future<Integer> operatorCall = racers.submit(() -> {
                    start.await();
                    return resolve(operator, stuck, completed(paypalRefundId)).getStatus();
                });
                Future<Boolean> webhookCall = racers.submit(() -> {
                    start.await();
                    return sendRefundWebhook(stuck, paypalRefundId);
                });
                start.countDown();
                String label = "회차 " + round;
                assertThat(operatorCall.get(60, TimeUnit.SECONDS)).as(label).isIn(200, 409);
                assertThat(webhookCall.get(60, TimeUnit.SECONDS)).as(label).isTrue();
                sendRefundWebhook(stuck, paypalRefundId);
                assertPostedOnce(paid, stuck, before, paypalRefundId, label);
            }
        } finally {
            racers.shutdownNow();
        }
    }

    private boolean sendRefundWebhook(Stuck stuck, String paypalRefundId) {
        webhooks.handle(SIGNATURE, refundWebhook(stuck, paypalRefundId).replace("@EVENT@", "WH-" + UUID.randomUUID()));
        return true;
    }

    /** 환불 분개 1건, 판매자 몫이 환불 원화만큼 한 번 줄어듦, 같은 refund id 의 provider 발 adjustment 0건, 끝 상태 하나. */
    private void assertPostedOnce(Paid paid, Stuck stuck, long sellerHeldBefore, String paypalRefundId, String label) {
        assertThat(refundJournals(stuck.refundId())).as(label).isEqualTo(1);
        assertThat(sellerHeldWon(paid.sellerId())).as(label).isEqualTo(sellerHeldBefore - stuck.amountWon());
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM payment_provider_adjustment WHERE provider_resource_id = ?
                """, Integer.class, paypalRefundId)).as(label).isZero();
        assertThat(jdbc.queryForMap("""
                SELECT operation.refund_state, request.payment_refund_status
                FROM payment_refund_operation operation
                JOIN order_refund_request request ON request.payment_refund_operation_id = operation.refund_operation_id
                WHERE operation.refund_operation_id = ?
                """, stuck.operationId())).as(label)
                .containsEntry("refund_state", "COMPLETED").containsEntry("payment_refund_status", "COMPLETED");
    }

    /** PayPal 이 준 refund id 는 저장했지만 결과를 모르는 환불로 만든다. */
    private void storeRefundId(Stuck stuck, String paypalRefundId) {
        jdbc.update("UPDATE payment_refund_operation SET provider_refund_id = ? WHERE refund_operation_id = ?",
                paypalRefundId, stuck.operationId());
    }

    private String refundState(Stuck stuck) {
        return jdbc.queryForObject("SELECT refund_state FROM payment_refund_operation WHERE refund_operation_id = ?",
                String.class, stuck.operationId());
    }

    private int operatorResolutions(Stuck stuck) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM domain_audit_event
                WHERE aggregate_type = 'payment_refund_operation' AND aggregate_id = ?
                  AND event_type = 'PAYMENT_REFUND_RESOLVED_BY_OPERATOR'
                """, Integer.class, stuck.operationId().toString());
    }

    /** 다른 트랜잭션이 그 행을 잠그고 있는가. 따로 연 연결로 기다리지 않고 잠가 보고 바로 놓는다. */
    private static boolean lockedElsewhere(String table, String idColumn, UUID id) throws SQLException {
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM " + table + " WHERE " + idColumn + " = ? FOR UPDATE NOWAIT")) {
            statement.setObject(1, id);
            statement.executeQuery().close();
            connection.rollback();
            return false;
        } catch (SQLException exception) {
            if (LOCK_NOT_AVAILABLE.equals(exception.getSQLState())) return true;
            throw exception;
        }
    }

    private static Connection connection() throws SQLException {
        Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
        connection.setAutoCommit(false);
        return connection;
    }

    private static String outcome(Future<?> racer) {
        try {
            return String.valueOf(racer.get());
        } catch (Exception exception) {
            return exception.toString();
        }
    }

    /**
     * 시험이 따로 연 연결로 쥔 행 잠금. 경합하는 경로를 이 잠금 뒤에 하나씩 세워 순서를 고정한다. 앱의 잠금 대기 순서를
     * 정하는 것은 PostgreSQL 대기열이라, 먼저 선 경로가 잠금을 놓은 뒤 먼저 진행한다.
     */
    private final class RowLock implements AutoCloseable {
        private final Connection connection;
        private final int pid;

        RowLock(String table, String idColumn, UUID id) throws SQLException {
            connection = connection();
            try (Statement statement = connection.createStatement();
                 ResultSet backend = statement.executeQuery("SELECT pg_backend_pid()")) {
                backend.next();
                pid = backend.getInt(1);
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT 1 FROM " + table + " WHERE " + idColumn + " = ? FOR UPDATE")) {
                statement.setObject(1, id);
                try (ResultSet row = statement.executeQuery()) {
                    assertThat(row.next()).as("잠글 %s 행", table).isTrue();
                }
            }
        }

        /**
         * 이 잠금 뒤에 기다리는 연결(앞선 대기자 뒤에 선 것 포함)이 {@code expected}개가 될 때까지 기다린다. 그 전에 경로가
         * 끝나면 이 행에서 줄을 서지 않은 것이다.
         */
        void awaitQueued(int expected, String who, Future<?>... racing) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (queued() < expected) {
                for (Future<?> racer : racing) {
                    if (racer.isDone()) fail(who + " 이(가) 잠긴 행에서 줄을 서지 않고 끝났다: " + outcome(racer));
                }
                if (System.nanoTime() > deadline) fail(who + " 이(가) 30초 안에 잠긴 행에서 줄을 서지 않았다");
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            }
        }

        private int queued() {
            return jdbc.queryForObject("""
                    WITH RECURSIVE queue(pid) AS (
                        SELECT pid FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))
                        UNION
                        SELECT waiting.pid FROM pg_stat_activity waiting
                        JOIN queue ON queue.pid = ANY(pg_blocking_pids(waiting.pid)))
                    SELECT COUNT(*) FROM queue
                    """, Integer.class, pid);
        }

        void release() throws SQLException {
            connection.commit();
        }

        @Override
        public void close() throws SQLException {
            connection.rollback();
            connection.close();
        }
    }

    /** PayPal 공식 명세(payments_payment_v2.json)의 PAYMENT.CAPTURE.REFUNDED 예시 모양. */
    private String refundWebhook(Stuck stuck, String paypalRefundId) {
        Map<String, Object> facts = jdbc.queryForMap("""
                SELECT attempt.provider_capture_id, operation.provider_amount_minor
                FROM payment_refund_operation operation
                JOIN payment_attempt attempt ON attempt.attempt_id = operation.attempt_id
                WHERE operation.refund_operation_id = ?
                """, stuck.operationId());
        return """
                {"id":"@EVENT@","event_type":"PAYMENT.CAPTURE.REFUNDED","resource_type":"refund",
                 "resource":{"id":"%s","status":"COMPLETED","amount":{"value":"%s","currency_code":"USD"},
                  "links":[{"href":"https://api.paypal.com/v2/payments/captures/%s","rel":"up","method":"GET"}]}}
                """.formatted(paypalRefundId, BigDecimal.valueOf((Long) facts.get("provider_amount_minor"), 2)
                .toPlainString(), facts.get("provider_capture_id"));
    }

    private static String completed(String providerRefundId) {
        return "{\"outcome\":\"COMPLETED\",\"providerRefundId\":\"" + providerRefundId + "\"}";
    }

    private static String path(Stuck stuck) {
        return "/api/internal/payment/refunds/" + stuck.operationId() + "/resolve-expired";
    }

    private MockHttpServletResponse resolve(Operator operator, Stuck stuck, String body) throws Exception {
        MockHttpServletRequestBuilder request = post(path(stuck))
                .header("Authorization", "Bearer " + operator.token())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
        return mockMvc.perform(request).andReturn().getResponse();
    }

    private static String field(MockHttpServletResponse response, String name) throws Exception {
        return JsonMapper.builder().build().readTree(response.getContentAsString()).path(name).asString();
    }

    /** PayPal 응답이 끊겨 결과를 모르는 환불. PayPal stub 에는 환불이 생겼고 우리는 그 id 를 모른다. */
    private Stuck unknownRefund(Paid paid, String key) {
        disconnectNextRefundResponse();
        RefundResponse.Refund refund = refunds.refund(new OrderRequest.Refund(paid.sellerId(), paid.orderId(), key,
                List.of(new OrderRequest.Refund.Item(paid.orderItemId(), 1))));
        assertThat(refund.paymentStatus()).isEqualTo(OrderRefundPaymentStatus.UNKNOWN);
        Map<String, Object> operation = jdbc.queryForMap("""
                SELECT operation.refund_operation_id, operation.provider_request_id
                FROM order_refund_request request
                JOIN payment_refund_operation operation
                  ON operation.refund_operation_id = request.payment_refund_operation_id
                WHERE request.refund_id = ?
                """, refund.refundId());
        return new Stuck(refund.refundId(), (UUID) operation.get("refund_operation_id"),
                operation.get("provider_request_id").toString(), refund.refundAmountWon());
    }

    /** 첫 요청 뒤 30일이 지나 다시 보내지 않고, 복구 worker가 창 끝에 운영자 검토로 넘긴 환불(ADR-0108). */
    private Stuck stuckRefund(Paid paid, String key) {
        Stuck stuck = unknownRefund(paid, key);
        jdbc.update("""
                UPDATE payment_refund_operation SET created_at = created_at - INTERVAL '31 days'
                WHERE refund_operation_id = ?
                """, stuck.operationId());
        jdbc.update("""
                UPDATE payment_recovery_job SET status = 'NEEDS_REVIEW', last_error_code = 'PROVIDER_RESULT_UNRESOLVED'
                WHERE payment_refund_operation_id = ?
                """, stuck.operationId());
        return stuck;
    }

    private String completedRefundId(Paid paid) {
        RefundResponse.Refund refund = refunds.refund(new OrderRequest.Refund(paid.sellerId(), paid.orderId(),
                "completed", List.of(new OrderRequest.Refund.Item(paid.orderItemId(), 1))));
        assertThat(refund.paymentStatus()).isEqualTo(OrderRefundPaymentStatus.COMPLETED);
        return refund.providerRefundId();
    }

    private Paid paidOrder(long unitPriceWon) {
        UUID sellerId = sellers.createSeller().sellerId();
        var product = products.createProduct(sellerId, new ProductRequest.CreateProduct("Expired refund product", null));
        String skuId = "expired-refund-" + UUID.randomUUID();
        products.registerSku(sellerId, product.productId(), new ProductRequest.RegisterSellerSku(skuId, unitPriceWon, 1));
        String buyerRef = "expired-refund-buyer-" + UUID.randomUUID();
        carts.setItemQuantity(sellerId, buyerRef, skuId, 1);
        CheckoutResponse checkout = checkouts.checkout(buyerRef, "expired-refund-checkout-" + UUID.randomUUID());
        CheckoutResponse pending = checkoutPayments.submit(checkout.checkoutId());
        OrderViewResponse.Order order = checkoutPayments.completeApproval(checkout.checkoutId(),
                approvalToken(pending.paymentApprovalUrl())).orders().get(0);
        assertThat(order.state()).isEqualTo(OrderState.PAID);
        UUID orderItemId = jdbc.queryForObject("SELECT order_item_id FROM order_item WHERE order_id = ?",
                UUID.class, order.orderId());
        return new Paid(sellerId, order.orderId(), orderItemId);
    }

    /** 판매자에게 남은 몫(SELLER_PAYABLE + SELLER_RESERVE, 대변 − 차변). */
    private long sellerHeldWon(UUID sellerId) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END), 0)
                FROM settlement_entry
                WHERE seller_id = ? AND account_code IN ('SELLER_PAYABLE', 'SELLER_RESERVE')
                """, Long.class, sellerId);
    }

    private int refundJournals(UUID refundId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM settlement_journal WHERE source_refund_id = ?",
                Integer.class, refundId);
    }

    private String jobStatus(Stuck stuck) {
        return jdbc.queryForObject("SELECT status FROM payment_recovery_job WHERE payment_refund_operation_id = ?",
                String.class, stuck.operationId());
    }

    private UUID newAccount() {
        UUID accountId = accounts.createAccount("operator-" + UUID.randomUUID() + "@example.test",
                passwordEncoder.encode(PASSWORD)).orElseThrow();
        accounts.createBuyer(accountId);
        accounts.verifyEmail(accountId, Instant.now());
        return accountId;
    }

    private Operator session(UUID accountId) {
        AccountResponse.Login login = accountService.login(new AccountRequest.Login(email(accountId), PASSWORD), origin());
        return new Operator(accountId, login.tokens().accessToken());
    }

    private void grant(UUID accountId) {
        jdbc.update("INSERT INTO payout_operator_account(account_id, granted_by) VALUES (?, 'integration-test')", accountId);
    }

    /** TOTP를 등록하고 2차 인증(복구 코드)을 거친 로그인 세션을 가진 지급 운영자(ADR-0094). */
    private Operator operator() {
        UUID accountId = newAccount();
        grant(accountId);
        AccountResponse.MfaEnrollment enrollment = accountService.startMfaEnrollment(accountId);
        String code = new TOTPGenerator.Builder(enrollment.secret()).build().now();
        String recoveryCode = accountService.confirmMfaEnrollment(accountId, code).recoveryCodes().get(0);
        AccountResponse.Login login = accountService.login(new AccountRequest.Login(email(accountId), PASSWORD), origin());
        assertThat(login.mfaRequired()).isTrue();
        return new Operator(accountId, accountService.completeMfaLogin(
                new AccountRequest.MfaChallenge(login.challengeToken(), null, recoveryCode)).accessToken());
    }

    private String email(UUID accountId) {
        return jdbc.queryForObject("SELECT email FROM user_account WHERE account_id = ?", String.class, accountId);
    }

    private String origin() {
        return "198.51.100." + (origins.incrementAndGet() % 250 + 1);
    }

    private record Paid(UUID sellerId, UUID orderId, UUID orderItemId) {
    }

    private record Stuck(UUID refundId, UUID operationId, String providerRequestId, long amountWon) {
    }

    private record Operator(UUID accountId, String token) {
    }
}

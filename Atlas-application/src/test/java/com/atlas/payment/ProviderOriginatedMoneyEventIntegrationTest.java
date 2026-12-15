package com.atlas.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.atlas.application.service.PayPalWebhookService;
import com.atlas.application.service.payout.PayoutHolds;
import com.atlas.catalog.dto.request.ProductRequest;
import com.atlas.catalog.service.ProductService;
import com.atlas.catalog.service.SellerService;
import com.atlas.order.dto.request.OrderRequest;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.dto.response.OrderViewResponse;
import com.atlas.order.model.OrderRefundPaymentStatus;
import com.atlas.order.model.OrderState;
import com.atlas.order.service.CartCheckoutService;
import com.atlas.order.service.CartService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.payment.dto.request.PaymentWebhookSignatureRequest;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.model.ProviderAdjustmentStatus;
import com.atlas.settlement.dto.request.SellerSettlementStatementRequest;
import com.atlas.settlement.dto.response.PayoutResponse;
import com.atlas.settlement.dto.response.SellerSettlementStatementResponse;
import com.atlas.settlement.model.SettlementStatementEntryType;
import com.atlas.settlement.service.SettlementBalanceCheckpointService;
import com.atlas.settlement.service.SettlementPayoutService;
import com.atlas.settlement.service.SettlementService;
import com.atlas.support.SharedPostgresContainer;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * PayPal 쪽에서 시작된 금전 사건(대시보드 환불, capture 역전, 분쟁)이 웹훅 경로로 들어왔을 때
 * 판매자 원장에 반영되는지 실제 PostgreSQL(V7 균형·append-only 트리거 포함)로 확인한다.
 */
@Testcontainers
@SpringBootTest
class ProviderOriginatedMoneyEventIntegrationTest extends PayPalIntegrationTestSupport {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create()
            .withDatabaseName("atlas")
            .withUsername("atlas")
            .withPassword("atlas");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
    }

    private static final PaymentWebhookSignatureRequest SIGNATURE = new PaymentWebhookSignatureRequest(
            "SHA256withRSA", "https://local.test/cert", "tx-provider-event", "signature-local",
            "2026-11-28T00:00:00Z");

    @Autowired private SellerService sellers;
    @Autowired private ProductService products;
    @Autowired private CartService carts;
    @Autowired private CartCheckoutService checkouts;
    @Autowired private CheckoutPaymentService checkoutPayments;
    @Autowired private OrderRefundService refunds;
    @Autowired private PayPalWebhookService webhooks;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private SettlementPayoutService payouts;
    @Autowired private PayoutHolds disputeHold;
    @Autowired private SettlementBalanceCheckpointService checkpoints;
    @Autowired private SettlementService settlementStatements;

    @Test
    void dashboardRefundDebitsSellerOnceAcrossDuplicateDeliveries() {
        Paid paid = paidOrder(10_000);
        long before = sellerHeldWon(paid.sellerId());
        String refundId = "DASH-" + UUID.randomUUID();
        String body = refundEvent("PAYMENT.CAPTURE.REFUNDED", refundId, paid.captureId(), paid.providerAmount());

        webhooks.handle(SIGNATURE, body.replace("@EVENT@", "WH-" + UUID.randomUUID()));
        webhooks.handle(SIGNATURE, body.replace("@EVENT@", "WH-" + UUID.randomUUID()));

        assertThat(providerRefundJournals(paid.orderId())).containsExactly(paid.totalWon());
        assertThat(sellerHeldWon(paid.sellerId())).isEqualTo(before - paid.totalWon());
        assertThat(webhookRetries(refundId)).isZero();
    }

    @Test
    void partialDashboardRefundThenReversalOfRemainderDebitsExactlyTheCapturedWon() {
        Paid paid = paidOrder(9_999);
        long before = sellerHeldWon(paid.sellerId());
        // 약 3분의 1(두 번 반영해도 나머지가 아니다)이면서 원화 환산이 나누어떨어지지 않는 금액을 고른다. 그래야 같은
        // 환불의 이중 반영도, 비율 내림이 남긴 1원 미만 차이를 마지막 건이 메우는지도 합으로 드러난다.
        long captureMinor = paid.providerAmount().movePointRight(2).longValueExact();
        long thirdMinor = captureMinor / 3;
        while (thirdMinor * paid.totalWon() % captureMinor == 0 && thirdMinor < captureMinor / 2) thirdMinor++;
        assertThat(thirdMinor * paid.totalWon() % captureMinor).isNotZero();
        BigDecimal third = BigDecimal.valueOf(thirdMinor, 2);
        String refundId = "DASH-" + UUID.randomUUID();
        String reversalId = "REV-" + UUID.randomUUID();

        String partialRefund = refundEvent("PAYMENT.CAPTURE.REFUNDED", refundId, paid.captureId(), third);
        webhooks.handle(SIGNATURE, partialRefund.replace("@EVENT@", "WH-" + UUID.randomUUID()));
        // 같은 refund 를 다른 event id 로 다시 받는다(PayPal 재전송·PAYMENT.REFUND.COMPLETED 동시 구독). 부분 환불이라
        // capture 남은 금액 검사로는 막히지 않으므로 provider refund id 멱등만이 이중 차감을 막는다.
        webhooks.handle(SIGNATURE, partialRefund.replace("@EVENT@", "WH-" + UUID.randomUUID()));
        webhooks.handle(SIGNATURE, refundEvent("PAYMENT.CAPTURE.REVERSED", reversalId, paid.captureId(),
                paid.providerAmount().subtract(third)).replace("@EVENT@", "WH-" + UUID.randomUUID()));

        List<Long> journals = providerRefundJournals(paid.orderId());
        assertThat(journals).hasSize(2);
        assertThat(journals.stream().mapToLong(Long::longValue).sum()).isEqualTo(paid.totalWon());
        assertThat(sellerHeldWon(paid.sellerId())).isEqualTo(before - paid.totalWon());
    }

    /**
     * 우리 부분 환불, 대시보드 부분 환불, 나머지 역전이 한 capture에 섞여도 원화 합이 capture와 정확히 같고,
     * 그 뒤 우리 환불은 남은 금액을 넘는다고 거절된다. 두 경로 중 하나라도 다른 쪽 합을 빼지 않으면 깨진다.
     */
    @Test
    void ourRefundDashboardRefundAndReversalShareOneRemainingCapture() {
        Paid paid = paidOrder(3_333, 3);
        OrderRequest.Refund oneUnit = new OrderRequest.Refund(paid.sellerId(), paid.orderId(), "atlas-1",
                List.of(new OrderRequest.Refund.Item(paid.orderItemId(), 1)));
        assertThat(refunds.refund(oneUnit).paymentStatus()).isEqualTo(OrderRefundPaymentStatus.COMPLETED);
        long ourMinor = jdbc.queryForObject("SELECT provider_amount_minor FROM payment_refund_operation WHERE attempt_id = ?",
                Long.class, paid.attemptId());
        long captureMinor = paid.providerAmount().movePointRight(2).longValueExact();
        // 역전 원화가 capture 비율 내림으로는 나머지와 맞지 않게 고른다. 그래야 역전이 "남은 전부"로 인식돼 남은 원화를
        // 통째로 받는지(우리 환불까지 뺀 남은 금액을 알아야 한다)가 원화 합으로 드러난다.
        long dashboardMinor = (captureMinor - ourMinor) / 2;
        while ((captureMinor - ourMinor - dashboardMinor) * paid.totalWon() % captureMinor == 0) dashboardMinor--;

        webhooks.handle(SIGNATURE, refundEvent("PAYMENT.CAPTURE.REFUNDED", "DASH-" + UUID.randomUUID(), paid.captureId(),
                BigDecimal.valueOf(dashboardMinor, 2)).replace("@EVENT@", "WH-" + UUID.randomUUID()));
        webhooks.handle(SIGNATURE, refundEvent("PAYMENT.CAPTURE.REVERSED", "REV-" + UUID.randomUUID(), paid.captureId(),
                BigDecimal.valueOf(captureMinor - ourMinor - dashboardMinor, 2))
                .replace("@EVENT@", "WH-" + UUID.randomUUID()));

        assertThat(providerRefundJournals(paid.orderId())).hasSize(3);
        assertThat(providerRefundJournals(paid.orderId()).stream().mapToLong(Long::longValue).sum())
                .isEqualTo(paid.totalWon());
        OrderRequest.Refund another = new OrderRequest.Refund(paid.sellerId(), paid.orderId(), "atlas-2",
                List.of(new OrderRequest.Refund.Item(paid.orderItemId(), 1)));
        assertThatThrownBy(() -> refunds.refund(another))
                .hasMessageContaining("Refund exceeds the captured payment amount");
        assertThat(providerRefundJournals(paid.orderId()).stream().mapToLong(Long::longValue).sum())
                .isEqualTo(paid.totalWon());
    }

    @Test
    void openDisputeIsHeldWithoutMovingMoney() {
        Paid paid = paidOrder(10_000);
        long before = sellerHeldWon(paid.sellerId());
        String disputeId = "PP-D-" + UUID.randomUUID();

        webhooks.handle(SIGNATURE, disputeEvent("CUSTOMER.DISPUTE.CREATED", disputeId, "OPEN", paid,
                paid.providerAmount(), null, null));

        assertThat(providerRefundJournals(paid.orderId())).isEmpty();
        assertThat(sellerHeldWon(paid.sellerId())).isEqualTo(before);
        assertThat(jdbc.queryForList("""
                SELECT kind, status, attempt_id, amount_won FROM payment_provider_adjustment WHERE provider_resource_id = ?
                """, disputeId)).containsExactly(Map.of("kind", "DISPUTE", "status", "HOLD",
                "attempt_id", paid.attemptId(), "amount_won", paid.totalWon()));
    }

    /**
     * PayPal 은 분쟁 금액을 묶어 둔다. 분쟁 중에 판매자 몫을 모두 송금하면 패소 차감을 받을 돈이 남지 않으므로 송금을
     * 보류하고, 판매자 승소로 끝나면 차감 없이 보류를 푼다. 분쟁 금액을 남기고도 송금할 몫이 있으면 막지 않는다.
     */
    @Test
    void openDisputeHoldsPayoutThatWouldLeaveLessThanTheDisputedAmountUntilSellerWins() {
        Paid paid = paidOrder(10_000);
        String disputeId = "PP-D-" + UUID.randomUUID();
        assertThat(disputeHold.holdReason(paid.sellerId())).isEmpty();

        webhooks.handle(SIGNATURE, disputeEvent("CUSTOMER.DISPUTE.CREATED", disputeId, "OPEN", paid,
                paid.providerAmount(), null, null));
        // 송금 전에는 분쟁 금액이 원장에 그대로 남아 있다.
        assertThat(disputeHold.holdReason(paid.sellerId())).isEmpty();
        Instant now = Instant.now();
        payouts.request(paid.sellerId(), now.minus(Duration.ofDays(1)), now.plus(Duration.ofDays(1)),
                "dispute-hold-" + UUID.randomUUID());
        assertThat(disputeHold.holdReason(paid.sellerId())).contains("OPEN_DISPUTE");

        webhooks.handle(SIGNATURE, disputeEvent("CUSTOMER.DISPUTE.UPDATED", disputeId, "UNDER_REVIEW", paid,
                paid.providerAmount(), null, null));
        assertThat(disputeHold.holdReason(paid.sellerId())).contains("OPEN_DISPUTE");
        webhooks.handle(SIGNATURE, disputeEvent("CUSTOMER.DISPUTE.RESOLVED", disputeId, "RESOLVED", paid,
                paid.providerAmount(), "RESOLVED_SELLER_FAVOUR", null));

        assertThat(disputeHold.holdReason(paid.sellerId())).isEmpty();
        assertThat(providerRefundJournals(paid.orderId())).isEmpty();
        assertThat(adjustmentStatus(disputeId)).isEqualTo("CLOSED");
        // 끝난 분쟁에 늦게 온 갱신 사건이 보류를 되살리지 않는다.
        webhooks.handle(SIGNATURE, disputeEvent("CUSTOMER.DISPUTE.UPDATED", disputeId, "OPEN", paid,
                paid.providerAmount(), null, null));
        assertThat(adjustmentStatus(disputeId)).isEqualTo("CLOSED");
        assertThat(disputeHold.holdReason(paid.sellerId())).isEmpty();
    }

    /**
     * 분쟁 보류 중에 판매자가 직접 전액 환불해도 막히지 않고, 그 뒤 분쟁이 구매자 승소로 끝나도 같은 돈을 두 번 차감하지
     * 않는다. 보류 행의 원화는 환불 전 값으로 남지만 분쟁이 끝나면 차감 없이 닫힌다(capture 남은 원화가 0이다).
     */
    @Test
    void refundDuringOpenDisputeIsNotDebitedAgainWhenTheBuyerWinsTheDispute() {
        Paid paid = paidOrder(10_000);
        long before = sellerHeldWon(paid.sellerId());
        String disputeId = "PP-D-" + UUID.randomUUID();
        webhooks.handle(SIGNATURE, disputeEvent("CUSTOMER.DISPUTE.CREATED", disputeId, "OPEN", paid,
                paid.providerAmount(), null, null));
        assertThat(adjustmentStatus(disputeId)).isEqualTo("HOLD");

        OrderRequest.Refund full = new OrderRequest.Refund(paid.sellerId(), paid.orderId(), "during-dispute",
                List.of(new OrderRequest.Refund.Item(paid.orderItemId(), 1)));
        assertThat(refunds.refund(full).paymentStatus()).isEqualTo(OrderRefundPaymentStatus.COMPLETED);
        assertThat(sellerHeldWon(paid.sellerId())).isEqualTo(before - paid.totalWon());

        webhooks.handle(SIGNATURE, disputeEvent("CUSTOMER.DISPUTE.RESOLVED", disputeId, "RESOLVED", paid,
                paid.providerAmount(), "RESOLVED_BUYER_FAVOUR", paid.providerAmount()));

        assertThat(adjustmentStatus(disputeId)).as("nothing remains to debit").isEqualTo("CLOSED");
        assertThat(providerRefundJournals(paid.orderId())).containsExactly(paid.totalWon());
        assertThat(sellerHeldWon(paid.sellerId())).isEqualTo(before - paid.totalWon());
        assertThat(disputeHold.holdReason(paid.sellerId())).isEmpty();
    }

    /** 판매자 패소면 돌려준 금액을 한 번 차감하고 보류를 푼다. 그 뒤 같은 capture 의 역전은 자동으로 빼지 않는다. */
    @Test
    void lostDisputeDebitsTheRefundedAmountOnceAndALaterReversalIsNotDebitedAgain() {
        Paid paid = paidOrder(10_000);
        long before = sellerHeldWon(paid.sellerId());
        // 일부 금액 분쟁이라야 뒤따르는 역전이 capture 남은 금액 검사에 막히지 않는다. 그래서 같은 돈의 이중 차감을
        // 막는 것은 "패소 차감한 분쟁 뒤의 역전은 검토로" 규칙뿐이다.
        BigDecimal half = BigDecimal.valueOf(paid.providerAmount().movePointRight(2).longValueExact() / 2, 2);
        String disputeId = "PP-D-" + UUID.randomUUID();
        String reversalId = "REV-" + UUID.randomUUID();
        webhooks.handle(SIGNATURE, disputeEvent("CUSTOMER.DISPUTE.CREATED", disputeId, "OPEN", paid, half, null, null));
        String resolved = disputeEvent("CUSTOMER.DISPUTE.RESOLVED", disputeId, "RESOLVED", paid, half,
                "RESOLVED_BUYER_FAVOUR", half);

        webhooks.handle(SIGNATURE, resolved);
        webhooks.handle(SIGNATURE, resolved);
        webhooks.handle(SIGNATURE, disputeEvent("CUSTOMER.DISPUTE.RESOLVED", disputeId, "RESOLVED", paid, half,
                "RESOLVED_BUYER_FAVOUR", half));
        webhooks.handle(SIGNATURE, refundEvent("PAYMENT.CAPTURE.REVERSED", reversalId, paid.captureId(), half)
                .replace("@EVENT@", "WH-" + UUID.randomUUID()));

        List<Long> journals = providerRefundJournals(paid.orderId());
        assertThat(journals).hasSize(1);
        assertThat(sellerHeldWon(paid.sellerId())).isEqualTo(before - journals.getFirst());
        assertThat(adjustmentStatus(disputeId)).isEqualTo("POSTED");
        assertThat(adjustmentStatus(reversalId)).isEqualTo("REVIEW");
        assertThat(disputeHold.holdReason(paid.sellerId())).isEmpty();
    }

    /** 분쟁 중 PayPal 이 capture 일부를 먼저 역전했으면(차지백) 패소 차감은 나머지만이다. 합이 돌려준 금액과 같다. */
    @Test
    void reversalDuringDisputeIsSubtractedFromTheLossDebit() {
        Paid paid = paidOrder(9_999);
        long before = sellerHeldWon(paid.sellerId());
        long captureMinor = paid.providerAmount().movePointRight(2).longValueExact();
        BigDecimal disputed = BigDecimal.valueOf(captureMinor / 2, 2);
        BigDecimal reversed = BigDecimal.valueOf(captureMinor / 5, 2);
        String disputeId = "PP-D-" + UUID.randomUUID();
        webhooks.handle(SIGNATURE, disputeEvent("CUSTOMER.DISPUTE.CREATED", disputeId, "OPEN", paid, disputed,
                null, null));
        webhooks.handle(SIGNATURE, refundEvent("PAYMENT.CAPTURE.REVERSED", "REV-" + UUID.randomUUID(),
                paid.captureId(), reversed).replace("@EVENT@", "WH-" + UUID.randomUUID()));

        webhooks.handle(SIGNATURE, disputeEvent("CUSTOMER.DISPUTE.RESOLVED", disputeId, "RESOLVED", paid, disputed,
                "RESOLVED_BUYER_FAVOUR", disputed));

        List<Long> journals = providerRefundJournals(paid.orderId());
        assertThat(journals).hasSize(2);
        long debited = journals.stream().mapToLong(Long::longValue).sum();
        // 센트 합은 돌려준 금액과 같다. 원화는 두 건이 각각 내림하므로 한 번에 환산한 값보다 최대 1원 작다.
        assertThat(jdbc.queryForObject("""
                SELECT SUM(provider_amount_minor) FROM payment_provider_adjustment
                WHERE attempt_id = ? AND status = 'POSTED'
                """, Long.class, paid.attemptId())).isEqualTo(captureMinor / 2);
        long oneShotWon = paid.totalWon() * (captureMinor / 2) / captureMinor;
        assertThat(debited).isBetween(oneShotWon - 1, oneShotWon);
        assertThat(sellerHeldWon(paid.sellerId())).isEqualTo(before - debited);
    }

    /**
     * PayPal 은 웹훅 순서를 보장하지 않는다. 같은 capture 의 일부 금액 분쟁이 판매자 패소로 끝나고 PayPal 이 같은 금액을
     * 역전으로도 알리면, 세 순서 모두 판매자 차감은 그 금액 한 번이다. 일부 금액이라 capture 남은 금액 검사는 두 번째
     * 차감을 막지 못하므로, 분쟁 차감의 역전 빼기와 "차감한 분쟁 뒤 역전은 검토" 규칙만이 이중 차감을 막는다.
     */
    @Test
    void disputeLossAndReversalOfTheSameMoneyDebitOnceInEveryDeliveryOrder() {
        for (String order : List.of("REVERSAL_CREATED_RESOLVED", "CREATED_RESOLVED_REVERSAL", "CREATED_REVERSAL_RESOLVED")) {
            Paid paid = paidOrder(10_000);
            long before = sellerHeldWon(paid.sellerId());
            long captureMinor = paid.providerAmount().movePointRight(2).longValueExact();
            BigDecimal half = BigDecimal.valueOf(captureMinor / 2, 2);
            String disputeId = "PP-D-" + UUID.randomUUID();
            String created = disputeEvent("CUSTOMER.DISPUTE.CREATED", disputeId, "OPEN", paid, half, null, null);
            String resolved = disputeEvent("CUSTOMER.DISPUTE.RESOLVED", disputeId, "RESOLVED", paid, half,
                    "RESOLVED_BUYER_FAVOUR", half);
            String reversal = refundEvent("PAYMENT.CAPTURE.REVERSED", "REV-" + UUID.randomUUID(), paid.captureId(),
                    half).replace("@EVENT@", "WH-" + UUID.randomUUID());
            List<String> deliveries = switch (order) {
                case "REVERSAL_CREATED_RESOLVED" -> List.of(reversal, created, resolved);
                case "CREATED_RESOLVED_REVERSAL" -> List.of(created, resolved, reversal);
                default -> List.of(created, reversal, resolved);
            };

            deliveries.forEach(body -> webhooks.handle(SIGNATURE, body));

            List<Long> journals = providerRefundJournals(paid.orderId());
            long expectedWon = paid.totalWon() * (captureMinor / 2) / captureMinor;
            assertThat(journals).as(order).hasSize(1);
            assertThat(journals.getFirst()).as(order).isEqualTo(expectedWon);
            assertThat(sellerHeldWon(paid.sellerId())).as(order).isEqualTo(before - expectedWon);
            assertThat(disputeHold.holdReason(paid.sellerId())).as(order).isEmpty();
        }
    }

    /** PayPal 보호로 끝난 분쟁(RESOLVED_WITH_PAYOUT)은 판매자 돈이 빠지지 않는다. 결과 코드가 없으면 검토로 보낸다. */
    @Test
    void disputeResolvedWithPayPalProtectionOrUnknownOutcomeDoesNotDebitTheSeller() {
        Paid paid = paidOrder(10_000);
        long before = sellerHeldWon(paid.sellerId());
        String protectedId = "PP-D-" + UUID.randomUUID();
        String unknownId = "PP-D-" + UUID.randomUUID();
        webhooks.handle(SIGNATURE, disputeEvent("CUSTOMER.DISPUTE.CREATED", protectedId, "OPEN", paid,
                paid.providerAmount(), null, null));

        webhooks.handle(SIGNATURE, disputeEvent("CUSTOMER.DISPUTE.RESOLVED", protectedId, "RESOLVED", paid,
                paid.providerAmount(), "RESOLVED_WITH_PAYOUT", paid.providerAmount()));
        webhooks.handle(SIGNATURE, disputeEvent("CUSTOMER.DISPUTE.RESOLVED", unknownId, "RESOLVED", paid,
                paid.providerAmount(), null, paid.providerAmount()));

        assertThat(adjustmentStatus(protectedId)).isEqualTo("CLOSED");
        assertThat(adjustmentStatus(unknownId)).isEqualTo("REVIEW");
        assertThat(providerRefundJournals(paid.orderId())).isEmpty();
        assertThat(sellerHeldWon(paid.sellerId())).isEqualTo(before);
    }

    /**
     * 차지백: PayPal 이 capture 를 역전해 판매자 몫을 이미 뺐고, 분쟁이 판매자 승소로 끝났다. 외부 분쟁에서 판매자가 이기면
     * 카드사가 역전 금액을 되돌리지만(PayPal disputes overview) REST 웹훅에는 "역전 취소" 사건이 없다. 그래서 자동으로
     * 돌려주지 않고 운영자 검토로 보낸다(수정 전에는 {@code CLOSED}로 끝나 신호가 없었다).
     */
    @Test
    void sellerWonChargebackGoesToOperatorReviewAndOneCreditBackRestoresTheReversedShare() {
        Paid paid = paidOrder(10_000);
        long before = sellerHeldWon(paid.sellerId());
        PayoutResponse.Summary summaryBefore = payouts.summary(paid.sellerId());
        String reversalId = "REV-" + UUID.randomUUID();
        String disputeId = "PP-D-" + UUID.randomUUID();
        webhooks.handle(SIGNATURE, refundEvent("PAYMENT.CAPTURE.REVERSED", reversalId, paid.captureId(),
                paid.providerAmount()).replace("@EVENT@", "WH-" + UUID.randomUUID()));
        webhooks.handle(SIGNATURE, disputeEvent("CUSTOMER.DISPUTE.CREATED", disputeId, "OPEN", paid,
                paid.providerAmount(), null, null));
        webhooks.handle(SIGNATURE, disputeEvent("CUSTOMER.DISPUTE.RESOLVED", disputeId, "RESOLVED", paid,
                paid.providerAmount(), "RESOLVED_SELLER_FAVOUR", null));

        assertThat(sellerHeldWon(paid.sellerId())).isEqualTo(before - paid.totalWon());
        assertThat(jdbc.queryForMap("""
                SELECT status, review_reason FROM payment_provider_adjustment WHERE provider_resource_id = ?
                """, disputeId)).containsEntry("status", "REVIEW")
                .containsEntry("review_reason", "REVERSAL_CREDIT_BACK_CHECK");

        // 역전 항목을 잔액 마감(V10) 아래로 넣은 뒤 재입금한다. 잔액 읽기는 마감 행 + 꼬리(재입금 항목)다.
        checkpoints.foldOnce(100_000, Duration.ZERO);
        checkpoints.foldOnce(100_000, Duration.ZERO);
        UUID reversal = adjustmentId(reversalId);
        String returnedFunds = "CB-" + UUID.randomUUID();
        var creditBack = refunds.creditBackProviderReversal(reversal, returnedFunds, "operator-account");
        assertThat(creditBack.status()).isEqualTo(ProviderAdjustmentStatus.POSTED);
        assertThat(refunds.creditBackProviderReversal(reversal, returnedFunds, "operator-account").adjustmentId())
                .as("같은 거래 id 재요청").isEqualTo(creditBack.adjustmentId());
        assertThatThrownBy(() -> refunds.creditBackProviderReversal(reversal, returnedFunds, "another-operator"))
                .as("같은 거래 id, 다른 운영자").isInstanceOfSatisfying(PaymentException.class,
                        conflict -> assertThat(conflict.code()).isEqualTo(PaymentException.Code.CONFLICT));

        assertThat(sellerHeldWon(paid.sellerId())).isEqualTo(before);
        PayoutResponse.Summary summaryAfter = payouts.summary(paid.sellerId());
        assertThat(summaryAfter.availablePayoutAmountWon()).isEqualTo(summaryBefore.availablePayoutAmountWon());
        assertThat(summaryAfter.reserveAmountWon()).isEqualTo(summaryBefore.reserveAmountWon());
        // 재입금 분개는 역전 분개 항목을 차변·대변만 바꾼 사본 한 벌이다(균형은 V7 지연 트리거가 커밋 때 확인했다).
        assertThat(journalEntries("source_credit_back_id", creditBack.adjustmentId()))
                .isEqualTo(journalEntries("source_refund_id", reversal).stream().map(entry -> Map.of(
                        "account_code", entry.get("account_code"), "amount_won", entry.get("amount_won"),
                        "entry_side", "DEBIT".equals(entry.get("entry_side")) ? "CREDIT" : "DEBIT")).toList());
        assertThat(adjustmentStatus(disputeId)).isEqualTo("CLOSED");
        var statement = settlementStatements.getSellerStatement(new SellerSettlementStatementRequest(
                paid.sellerId(), Instant.now().minus(Duration.ofDays(1)), Instant.now().plus(Duration.ofDays(1)),
                100, null));
        assertThat(statement.items()).extracting(SellerSettlementStatementResponse.Entry::type,
                SellerSettlementStatementResponse.Entry::signedAmountWon).containsExactlyInAnyOrder(
                tuple(SettlementStatementEntryType.CHECKOUT_ALLOCATION, paid.totalWon()),
                tuple(SettlementStatementEntryType.REFUND_REVERSAL, -paid.totalWon()),
                tuple(SettlementStatementEntryType.CREDIT_BACK, paid.totalWon()));
        assertThat(statement.totals().refundReversalAmountWon()).isZero();

        // 다른 거래로 같은 역전을 다시 되돌리거나, 쓴 거래 id 를 다른 역전에 쓰지 못한다.
        assertThatThrownBy(() -> refunds.creditBackProviderReversal(reversal, "CB-" + UUID.randomUUID(), "operator"))
                .isInstanceOfSatisfying(PaymentException.class,
                        conflict -> assertThat(conflict.code()).isEqualTo(PaymentException.Code.CONFLICT));
        Paid other = paidOrder(10_000);
        String otherReversal = "REV-" + UUID.randomUUID();
        webhooks.handle(SIGNATURE, refundEvent("PAYMENT.CAPTURE.REVERSED", otherReversal, other.captureId(),
                other.providerAmount()).replace("@EVENT@", "WH-" + UUID.randomUUID()));
        assertThatThrownBy(() -> refunds.creditBackProviderReversal(adjustmentId(otherReversal), returnedFunds,
                "operator")).isInstanceOfSatisfying(PaymentException.class,
                        conflict -> assertThat(conflict.code()).isEqualTo(PaymentException.Code.CONFLICT));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM settlement_journal WHERE source_credit_back_id IS NOT NULL"
                + " AND source_order_id IN (?, ?)", Integer.class, paid.orderId(), other.orderId())).isEqualTo(1);

        // 돌려받은 capture 는 다시 우리 환불의 남은 금액이다.
        assertThat(refunds.refund(new OrderRequest.Refund(paid.sellerId(), paid.orderId(), "after-credit-back",
                List.of(new OrderRequest.Refund.Item(paid.orderItemId(), 1)))).paymentStatus())
                .isEqualTo(OrderRefundPaymentStatus.COMPLETED);
        assertThat(sellerHeldWon(paid.sellerId())).isEqualTo(before - paid.totalWon());
    }

    private UUID adjustmentId(String providerResourceId) {
        return jdbc.queryForObject("SELECT adjustment_id FROM payment_provider_adjustment WHERE provider_resource_id = ?",
                UUID.class, providerResourceId);
    }

    private List<Map<String, Object>> journalEntries(String sourceColumn, UUID sourceId) {
        return jdbc.queryForList("""
                SELECT e.account_code, e.entry_side, e.amount_won FROM settlement_entry e
                JOIN settlement_journal j ON j.journal_id = e.journal_id
                WHERE j.%s = ? ORDER BY e.account_code, e.entry_side
                """.formatted(sourceColumn), sourceId);
    }

    @Test
    void refundWebhookForOurOwnUnpricedRefundIsNotPostedAsProviderOriginated() {
        Paid paid = paidOrder(10_000);
        OrderRequest.Refund request = new OrderRequest.Refund(paid.sellerId(), paid.orderId(), "own-refund",
                List.of(new OrderRequest.Refund.Item(paid.orderItemId(), 1)));
        disconnectNextRefundResponse();
        assertThat(refunds.refund(request).paymentStatus()).isEqualTo(OrderRefundPaymentStatus.UNKNOWN);
        Map<String, Object> operation = jdbc.queryForMap("""
                SELECT provider_request_id, provider_refund_id, provider_amount_minor
                FROM payment_refund_operation WHERE attempt_id = ?
                """, paid.attemptId());
        assertThat(operation.get("provider_refund_id")).isNull();
        String providerRefundId = stubRefundIdForRequest(operation.get("provider_request_id").toString());
        BigDecimal amount = BigDecimal.valueOf((Long) operation.get("provider_amount_minor"), 2);

        // PayPal 에는 우리 환불이 생겼지만 응답이 끊겨 id 를 아직 저장하지 못했다. 이 웹훅을 외부 환불로
        // 기록하면 우리 환불이 나중에 확정될 때 같은 돈을 판매자에게서 두 번 뺀다.
        webhooks.handle(SIGNATURE, refundEvent("PAYMENT.CAPTURE.REFUNDED", providerRefundId, paid.captureId(), amount)
                .replace("@EVENT@", "WH-" + UUID.randomUUID()));
        assertThat(adjustments(providerRefundId)).isZero();

        assertThat(refunds.refund(request).paymentStatus()).isEqualTo(OrderRefundPaymentStatus.COMPLETED);
        webhooks.handle(SIGNATURE, refundEvent("PAYMENT.CAPTURE.REFUNDED", providerRefundId, paid.captureId(), amount)
                .replace("@EVENT@", "WH-" + UUID.randomUUID()));
        assertThat(adjustments(providerRefundId)).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM settlement_journal WHERE source_order_id = ? AND source_refund_id IS NOT NULL
                """, Integer.class, paid.orderId())).isEqualTo(1);
    }

    /** PayPal 공식 명세(payments_payment_v2.json)의 PAYMENT.CAPTURE.REFUNDED 예시 모양: capture 는 links 의 rel=up 으로만 이어진다. */
    private static String refundEvent(String eventType, String refundId, String captureId, BigDecimal amount) {
        return """
                {"id":"@EVENT@","event_type":"%s","resource_type":"refund",
                 "resource":{"id":"%s","status":"COMPLETED","amount":{"value":"%s","currency_code":"USD"},
                  "links":[{"href":"https://api.paypal.com/v2/payments/refunds/%s","rel":"self","method":"GET"},
                           {"href":"https://api.paypal.com/v2/payments/captures/%s","rel":"up","method":"GET"}]}}
                """.formatted(eventType, refundId, amount.toPlainString(), refundId, captureId);
    }

    /** PayPal 공식 명세(customer_disputes_v1.json)의 분쟁 자원 모양. 결과는 dispute_outcome 에 있다. */
    private static String disputeEvent(String eventType, String disputeId, String status, Paid paid,
            BigDecimal disputed, String outcome, BigDecimal refunded) {
        String outcomeJson = outcome == null && refunded == null ? "" : """
                ,"dispute_outcome":{%s%s}""".formatted(
                outcome == null ? "" : "\"outcome_code\":\"" + outcome + "\"",
                refunded == null ? "" : (outcome == null ? "" : ",") + "\"amount_refunded\":{\"currency_code\":\""
                        + paid.providerCurrency() + "\",\"value\":\"" + refunded.toPlainString() + "\"}");
        return """
                {"id":"WH-%s","event_type":"%s","resource_type":"dispute",
                 "resource":{"dispute_id":"%s","status":"%s","reason":"MERCHANDISE_OR_SERVICE_NOT_RECEIVED",
                  "dispute_amount":{"currency_code":"%s","value":"%s"},
                  "disputed_transactions":[{"seller_transaction_id":"%s"}]%s}}
                """.formatted(UUID.randomUUID(), eventType, disputeId, status, paid.providerCurrency(),
                disputed.toPlainString(), paid.captureId(), outcomeJson.strip());
    }

    private String adjustmentStatus(String providerResourceId) {
        return jdbc.queryForObject("SELECT status FROM payment_provider_adjustment WHERE provider_resource_id = ?",
                String.class, providerResourceId);
    }

    private Paid paidOrder(long unitPriceWon) {
        return paidOrder(unitPriceWon, 1);
    }

    private Paid paidOrder(long unitPriceWon, int quantity) {
        UUID sellerId = sellers.createSeller().sellerId();
        var product = products.createProduct(sellerId, new ProductRequest.CreateProduct("Provider event product", null));
        String skuId = "provider-event-" + UUID.randomUUID();
        products.registerSku(sellerId, product.productId(), new ProductRequest.RegisterSellerSku(skuId, unitPriceWon, quantity));
        String buyerRef = "provider-event-buyer-" + UUID.randomUUID();
        carts.setItemQuantity(sellerId, buyerRef, skuId, quantity);
        CheckoutResponse checkout = checkouts.checkout(buyerRef, "provider-event-checkout-" + UUID.randomUUID());
        CheckoutResponse pending = checkoutPayments.submit(checkout.checkoutId());
        OrderViewResponse.Order order = checkoutPayments.completeApproval(checkout.checkoutId(),
                approvalToken(pending.paymentApprovalUrl())).orders().get(0);
        assertThat(order.state()).isEqualTo(OrderState.PAID);
        Map<String, Object> attempt = jdbc.queryForMap("""
                SELECT attempt_id, provider_capture_id, provider_amount_minor, provider_currency, total_won
                FROM payment_attempt WHERE checkout_id = ?
                """, checkout.checkoutId());
        UUID orderItemId = jdbc.queryForObject("SELECT order_item_id FROM order_item WHERE order_id = ?",
                UUID.class, order.orderId());
        return new Paid(sellerId, order.orderId(), orderItemId, (UUID) attempt.get("attempt_id"),
                (String) attempt.get("provider_capture_id"),
                BigDecimal.valueOf((Long) attempt.get("provider_amount_minor"), 2),
                (String) attempt.get("provider_currency"), (Long) attempt.get("total_won"));
    }

    /** 판매자에게 남은 몫(SELLER_PAYABLE + SELLER_RESERVE, 대변 − 차변). */
    private long sellerHeldWon(UUID sellerId) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END), 0)
                FROM settlement_entry
                WHERE seller_id = ? AND account_code IN ('SELLER_PAYABLE', 'SELLER_RESERVE')
                """, Long.class, sellerId);
    }

    private List<Long> providerRefundJournals(UUID orderId) {
        return jdbc.queryForList("""
                SELECT gross_amount_won FROM settlement_journal
                WHERE source_order_id = ? AND source_refund_id IS NOT NULL
                ORDER BY recorded_at, journal_id
                """, Long.class, orderId);
    }

    private int webhookRetries(String resourceId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM paypal_webhook_retry WHERE resource_id = ?",
                Integer.class, resourceId);
    }

    private int adjustments(String providerResourceId) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM payment_provider_adjustment WHERE provider_resource_id = ?
                """, Integer.class, providerResourceId);
    }

    private record Paid(UUID sellerId, UUID orderId, UUID orderItemId, UUID attemptId, String captureId,
            BigDecimal providerAmount, String providerCurrency, long totalWon) {
    }
}

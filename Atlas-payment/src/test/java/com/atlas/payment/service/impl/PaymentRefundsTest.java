package com.atlas.payment.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.model.PaymentPhase;
import com.atlas.payment.model.PaymentRefundState;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.persistence.entity.PaymentAttempt;
import com.atlas.payment.persistence.entity.PaymentRefundOperation;
import com.atlas.payment.persistence.projection.RefundedTotals;
import com.atlas.payment.provider.PaymentProvider;
import com.atlas.payment.repository.PaymentAttemptRepository;
import com.atlas.payment.repository.PaymentRecoveryRepository;
import com.atlas.payment.repository.PaymentRefundRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.JdkIdGenerator;
import com.atlas.payment.dto.response.PaymentProviderResponse;
import com.atlas.payment.repository.PaymentWebhookEventRepository;
import org.junit.jupiter.api.Nested;
import org.springframework.transaction.TransactionDefinition;

/**
 * 환불 예약의 금액 불변식을 저장소를 흉내 내는 상태(누적 환불 원화·센트)로 확인한다. 부분 환불마다 PayPal에 보낼
 * 센트가 누적 반올림에서 이미 환불한 센트를 뺀 값이어야 하고, 마지막 환불에서 센트 합이 capture 센트와 정확히 같아야 한다.
 * SQL 가드(ADR-0162)는 PostgreSQL 통합 시험이 지키므로 여기서는 Java 쪽 산술과 거절 규칙만 본다.
 */
class PaymentRefundsTest {
    private static final BigDecimal RATE = new BigDecimal("1332.4");
    private static final long CAPTURE_WON = 10_007;
    private static final long CAPTURE_CENTS = 751;

    private final UUID orderId = UUID.randomUUID();
    private final UUID attemptId = UUID.randomUUID();
    private final PaymentAttempt attempt = new PaymentAttempt(orderId, attemptId, PaymentState.CAPTURED,
            PaymentPhase.CAPTURE, false);
    private final PaymentAttemptRepository attempts = mock(PaymentAttemptRepository.class);
    private final PaymentRefundRepository refunds = mock(PaymentRefundRepository.class);
    private final List<Long> reservedWon = new ArrayList<>();
    private final List<Long> reservedCents = new ArrayList<>();
    /** 저장소가 합산해 돌려주는 누적 환불(우리 환불). provider 발 환불은 {@link #providerOriginatedCents}로 더한다. */
    private long refundedWon;
    private long refundedCents;
    private long providerOriginatedCents;
    private final PaymentRefunds workflow;

    PaymentRefundsTest() {
        attempt.setProviderCaptureId("CAPTURE-1");
        attempt.setTotalWon(CAPTURE_WON);
        attempt.setFxSnapshot(RATE, "BOK_ECOS", LocalDate.of(2026, 12, 9), CAPTURE_CENTS, "USD");
        PaymentProvider psp = mock(PaymentProvider.class);
        when(psp.requiresFxSnapshot()).thenReturn(true);
        when(attempts.findByOrderId(orderId)).thenReturn(Optional.of(attempt));
        when(attempts.findWithLockByAttemptId(attemptId)).thenReturn(Optional.of(attempt));
        when(refunds.findByAttemptIdAndIdempotencyKeyForUpdate(any(), any())).thenReturn(Optional.empty());
        when(refunds.refundedTotalsForAttempt(attemptId)).thenAnswer(call ->
                new RefundedTotals(refundedCents + providerOriginatedCents, refundedWon));
        when(refunds.reserve(any(), eq(attemptId), any(), any(), anyLong(), anyLong(), any(), any(), any()))
                .thenAnswer(call -> {
                    long won = call.getArgument(4);
                    long cents = call.getArgument(5);
                    reservedWon.add(won);
                    reservedCents.add(cents);
                    refundedWon += won;
                    refundedCents += cents;
                    return new PaymentRefundOperation(UUID.randomUUID(), attemptId, "CAPTURE-1", call.getArgument(3), won,
                            "KRW", cents, "USD", UUID.randomUUID(), null, null, PaymentRefundState.PENDING,
                            Instant.parse("2026-12-10T00:00:00Z"), Instant.parse("2026-12-10T00:00:00Z"));
                });
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        workflow = new PaymentRefunds(attempts, refunds,
                mock(PaymentRecoveryRepository.class), new TransactionTemplate(transactionManager), psp,
                Duration.ofSeconds(30), Duration.ofSeconds(2), Duration.ofSeconds(10),
                new JdkIdGenerator(), Clock.systemUTC());
    }

    private PaymentException rejected(long amountWon, String key) {
        return assertThrows(PaymentException.class, () -> workflow.prepareRefundOrder(orderId, key, amountWon));
    }

    /** 1,000원씩 10번 환불한 뒤 남은 7원을 환불하면 센트 합이 capture 751센트와 정확히 같다(마지막 센트를 잃지 않는다). */
    @Test
    void partialRefundCentsNeverExceedTheCaptureAndTheFinalRefundLandsOnItExactly() {
        for (int i = 1; i <= 10; i++) {
            workflow.prepareRefundOrder(orderId, "refund-" + i, 1_000);
            assertThat(refundedCents).as("after %d partial refunds", i).isLessThanOrEqualTo(CAPTURE_CENTS - 1);
        }
        assertThat(reservedCents).allSatisfy(cents -> assertThat(cents).isPositive());
        assertEquals(750, refundedCents);

        workflow.prepareRefundOrder(orderId, "refund-last", 7);

        assertEquals(CAPTURE_WON, refundedWon);
        assertEquals(CAPTURE_CENTS, refundedCents);
        assertEquals(1, reservedCents.getLast());
    }

    /** capture 원화를 넘는 환불은 거절하고, 남은 원화 전액(= capture 전액)은 받는다. 거절은 아무것도 예약하지 않는다. */
    @Test
    void refundAboveTheCapturedWonIsRejectedButTheExactRemainderIsAccepted() {
        assertEquals(PaymentException.Code.INVALID_REQUEST, rejected(CAPTURE_WON + 1, "too-much").code());
        verify(refunds, never()).reserve(any(), any(), any(), any(), anyLong(), anyLong(), any(), any(), any());

        workflow.prepareRefundOrder(orderId, "all", CAPTURE_WON);

        assertEquals(List.of(CAPTURE_CENTS), reservedCents);
    }

    /** 0원·음수 환불과 PayPal 최소 단위(0.01달러) 미만 환불은 거절한다. */
    @Test
    void nonPositiveAndBelowOneCentRefundsAreRejected() {
        assertEquals(PaymentException.Code.INVALID_REQUEST, rejected(0, "zero").code());
        assertEquals(PaymentException.Code.INVALID_REQUEST, rejected(-1, "negative").code());
        // 1원 = 0.00075달러: 센트로 반올림하면 0이라 PayPal 최소 단위 미만이다.
        assertEquals(PaymentException.Code.INVALID_REQUEST, rejected(1, "tiny").code());
        assertThat(reservedWon).isEmpty();

        // 1,000원(75센트)을 환불한 뒤 1원 추가: 누적 1,001원도 75센트라 이번 환불은 0센트다. 0센트 환불을 예약하지 않는다.
        workflow.prepareRefundOrder(orderId, "first", 1_000);
        assertEquals(PaymentException.Code.INVALID_REQUEST, rejected(1, "one-won-more").code());
        assertEquals(List.of(1_000L), reservedWon);
        assertEquals(75, refundedCents);
    }

    /** provider 쪽 환불·차감이 capture 센트를 이미 소진했으면, 우리 원화 한도가 남아 있어도 환불하지 않는다. */
    @Test
    void refundIsRejectedWhenProviderOriginatedRefundsAlreadyConsumedTheCaptureCents() {
        providerOriginatedCents = CAPTURE_CENTS;

        assertEquals(PaymentException.Code.INVALID_REQUEST, rejected(1_000, "after-dispute").code());
        assertThat(reservedWon).isEmpty();
    }

    /** 결제가 CAPTURED가 아니면 환불을 예약하지 않는다. */
    @Test
    void onlyACapturedPaymentCanBeRefunded() {
        attempt.setState(PaymentState.AUTHORIZED);

        assertEquals(PaymentException.Code.INVALID_REQUEST, rejected(1_000, "not-captured").code());
        assertThat(reservedWon).isEmpty();
    }

    @Nested
    static class PaymentCaptureCancellationFenceTest {

        @Test
        void cancellationFenceStopsAnotherServiceInstanceFromReservingCapture() {
            UUID checkoutId = UUID.randomUUID();
            PaymentAttempt attempt = new PaymentAttempt(null, checkoutId, UUID.randomUUID(),
                    PaymentState.AUTHORIZED, PaymentPhase.CAPTURE, true);
            PaymentAttemptRepository repository = mock(PaymentAttemptRepository.class);
            when(repository.findWithLockByCheckoutId(checkoutId)).thenReturn(Optional.of(attempt));
            when(repository.findByCheckoutId(checkoutId)).thenReturn(Optional.of(attempt));
            when(repository.findWithLockByAttemptId(attempt.getAttemptId())).thenReturn(Optional.of(attempt));
            PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
            when(transactions.getTransaction(any(TransactionDefinition.class))).thenAnswer(inv -> new SimpleTransactionStatus());
            PaymentProvider provider = mock(PaymentProvider.class);
            PaymentServiceImpl canceller = service(repository, transactions, provider);
            PaymentServiceImpl reconciler = service(repository, transactions, provider);

            canceller.prohibitNewCheckoutCapture(checkoutId);
            assertThat(reconciler.reconcileCheckout(checkoutId, "reconcile").state()).isEqualTo(PaymentState.AUTHORIZED);
            verify(provider, never()).perform(any());
        }

        @Test
        void reservedOrUnknownCaptureStillReconcilesAfterFence() {
            for (PaymentState state : new PaymentState[]{PaymentState.CAPTURE_PENDING, PaymentState.UNKNOWN}) {
                UUID checkoutId = UUID.randomUUID();
                PaymentAttempt attempt = new PaymentAttempt(null, checkoutId, UUID.randomUUID(),
                        state, PaymentPhase.CAPTURE, true);
                attempt.setTotalWon(1_000);
                PaymentAttemptRepository repository = mock(PaymentAttemptRepository.class);
                when(repository.databaseNow()).thenReturn(Instant.EPOCH);
                when(repository.findWithLockByCheckoutId(checkoutId)).thenReturn(Optional.of(attempt));
                when(repository.findByCheckoutId(checkoutId)).thenReturn(Optional.of(attempt));
                when(repository.findWithLockByAttemptId(attempt.getAttemptId())).thenReturn(Optional.of(attempt));
                PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
                when(transactions.getTransaction(any(TransactionDefinition.class)))
                        .thenAnswer(inv -> new SimpleTransactionStatus());
                PaymentProvider provider = mock(PaymentProvider.class);
                when(provider.providerCurrency()).thenReturn("KRW");
                when(provider.perform(any())).thenReturn(new PaymentProviderResponse(
                        PaymentProviderResponse.Outcome.CAPTURED, null, null, "captured", null));
                PaymentServiceImpl service = service(repository, transactions, provider);

                service.prohibitNewCheckoutCapture(checkoutId);
                assertThat(service.reconcileCheckoutForCancellation(checkoutId, "cancel").state())
                        .isEqualTo(PaymentState.CAPTURED);
                verify(provider).perform(any());
            }
        }

        // 저장소를 공유하는 단위 테스트이므로 실제 DB 잠금 경합이나 롤백은 검증하지 않는다.
        private static PaymentServiceImpl service(PaymentAttemptRepository repository,
                PlatformTransactionManager transactions, PaymentProvider provider) {
            return PaymentServiceFactory.create(repository, mock(PaymentRefundRepository.class),
                    mock(PaymentWebhookEventRepository.class), mock(PaymentRecoveryRepository.class),
                    transactions, provider, mock(FxConversionService.class), "https://example.test");
        }

    }
}

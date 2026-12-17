package com.atlas.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.application.persistence.projection.ReconciliationDrift;
import com.atlas.application.repository.ReconciliationFindingRepository;
import com.atlas.order.dto.response.OrderRefundReconciliationResponse;
import com.atlas.order.service.OrderRefundReconciliationQueryService;
import com.atlas.payment.dto.response.PaymentReconciliationResponse;
import com.atlas.payment.model.PaymentRefundResultStatus;
import com.atlas.payment.service.PaymentReconciliationQueryService;
import com.atlas.order.model.OrderRefundPaymentStatus;
import java.util.Map;
import com.atlas.settlement.dto.response.SettlementReconciliationResponse;
import com.atlas.settlement.service.SettlementReconciliationQuery;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ReconciliationFindingServiceTest {
    @Test
    void scanCollectsRefundResultNotDeliveredAndOrderMismatchDrifts() {
        ReconciliationFindingRepository findings = mock(ReconciliationFindingRepository.class);
        OrderRefundReconciliationQueryService orderRefunds = mock(OrderRefundReconciliationQueryService.class);
        PaymentReconciliationQueryService payment = mock(PaymentReconciliationQueryService.class);
        SettlementReconciliationQuery settlement = mock(SettlementReconciliationQuery.class);
        Clock clock = Clock.fixed(Instant.parse("2026-12-16T00:00:00Z"), ZoneOffset.UTC);
        UUID stale = UUID.randomUUID();
        UUID matched = UUID.randomUUID();
        UUID statusMismatch = UUID.randomUUID();
        UUID amountMismatch = UUID.randomUUID();
        UUID missingOrder = UUID.randomUUID();

        when(payment.staleRefundResultOutboxIds(any())).thenReturn(List.of(stale));
        when(payment.deliveredRefundResultDeliveries()).thenReturn(List.of(
                new PaymentReconciliationResponse.RefundResultDelivery(matched, 1000, PaymentRefundResultStatus.COMPLETED),
                new PaymentReconciliationResponse.RefundResultDelivery(statusMismatch, 1000,
                        PaymentRefundResultStatus.FAILED),
                new PaymentReconciliationResponse.RefundResultDelivery(amountMismatch, 900,
                        PaymentRefundResultStatus.COMPLETED),
                new PaymentReconciliationResponse.RefundResultDelivery(missingOrder, 1000,
                        PaymentRefundResultStatus.COMPLETED)));
        when(orderRefunds.paymentRefundFactsByOperationIds(any())).thenReturn(Map.of(
                matched, new OrderRefundReconciliationResponse.PaymentRefundFact(UUID.randomUUID(), 1000,
                        OrderRefundPaymentStatus.COMPLETED),
                statusMismatch, new OrderRefundReconciliationResponse.PaymentRefundFact(UUID.randomUUID(), 1000,
                        OrderRefundPaymentStatus.PENDING),
                amountMismatch, new OrderRefundReconciliationResponse.PaymentRefundFact(UUID.randomUUID(), 1000,
                        OrderRefundPaymentStatus.COMPLETED)));

        ReconciliationFindingService service = new ReconciliationFindingService(
                findings, orderRefunds, payment, settlement, clock);

        assertThat(service.scan()).isEqualTo(4);
        ArgumentCaptor<ReconciliationDrift> captor = ArgumentCaptor.forClass(ReconciliationDrift.class);
        verify(findings, times(4)).upsert(captor.capture(), any());
        assertThat(captor.getAllValues()).containsExactlyInAnyOrder(
                new ReconciliationDrift("REFUND_RESULT_EVENT_NOT_DELIVERED", "PAYMENT_REFUND_OPERATION",
                        stale.toString()),
                new ReconciliationDrift("REFUND_RESULT_OUTBOX_ORDER_MISMATCH", "PAYMENT_REFUND_OPERATION",
                        statusMismatch.toString()),
                new ReconciliationDrift("REFUND_RESULT_OUTBOX_ORDER_MISMATCH", "PAYMENT_REFUND_OPERATION",
                        amountMismatch.toString()),
                new ReconciliationDrift("REFUND_RESULT_OUTBOX_ORDER_MISMATCH", "PAYMENT_REFUND_OPERATION",
                        missingOrder.toString()));
    }

    @Test
    void scanCollectsTheSameThreeDriftChecksFromOwnerContracts() {
        ReconciliationFindingRepository findings = mock(ReconciliationFindingRepository.class);
        OrderRefundReconciliationQueryService orderRefunds = mock(OrderRefundReconciliationQueryService.class);
        PaymentReconciliationQueryService payment = mock(PaymentReconciliationQueryService.class);
        SettlementReconciliationQuery settlement = mock(SettlementReconciliationQuery.class);
        Clock clock = Clock.fixed(Instant.parse("2026-12-16T00:00:00Z"), ZoneOffset.UTC);

        UUID seller = UUID.randomUUID();
        UUID otherSeller = UUID.randomUUID();
        UUID priced = UUID.randomUUID();
        UUID mismatchedAmount = UUID.randomUUID();
        UUID mismatchedSeller = UUID.randomUUID();
        UUID missingJournal = UUID.randomUUID();
        UUID missingPaymentOperation = UUID.randomUUID();
        UUID operationPriced = UUID.randomUUID();
        UUID operationMismatchedAmount = UUID.randomUUID();
        UUID operationMismatchedSeller = UUID.randomUUID();
        UUID operationMissingJournal = UUID.randomUUID();
        UUID operationMissingInPayment = UUID.randomUUID();
        UUID capturedWithoutJournal = UUID.randomUUID();
        UUID capturedWithJournal = UUID.randomUUID();
        UUID journalWithAttempt = UUID.randomUUID();
        UUID journalWithoutAttempt = UUID.randomUUID();
        UUID missingAttempt = UUID.randomUUID();

        when(orderRefunds.completedPaymentRefunds()).thenReturn(List.of(
                new OrderRefundReconciliationResponse.CompletedPaymentRefund(priced, seller, 1000, operationPriced),
                new OrderRefundReconciliationResponse.CompletedPaymentRefund(mismatchedAmount, seller, 1000,
                        operationMismatchedAmount),
                new OrderRefundReconciliationResponse.CompletedPaymentRefund(mismatchedSeller, seller, 1000,
                        operationMismatchedSeller),
                new OrderRefundReconciliationResponse.CompletedPaymentRefund(missingJournal, seller, 1000,
                        operationMissingJournal),
                new OrderRefundReconciliationResponse.CompletedPaymentRefund(missingPaymentOperation, seller, 1000,
                        operationMissingInPayment)));
        when(payment.existingRefundOperationIds(any())).thenReturn(
                Set.of(operationPriced, operationMismatchedAmount, operationMismatchedSeller, operationMissingJournal));
        when(settlement.refundJournals(any())).thenReturn(List.of(
                new SettlementReconciliationResponse.RefundJournal(priced, 1000, seller),
                new SettlementReconciliationResponse.RefundJournal(mismatchedAmount, 900, seller),
                new SettlementReconciliationResponse.RefundJournal(mismatchedSeller, 1000, otherSeller)));
        when(payment.capturedAttemptIdsWithOrder()).thenReturn(
                Set.of(capturedWithoutJournal, capturedWithJournal));
        when(settlement.captureSourcesWithJournal(any())).thenReturn(Set.of(capturedWithJournal));
        when(settlement.captureJournalSources()).thenReturn(List.of(
                new SettlementReconciliationResponse.CaptureJournal(journalWithAttempt, capturedWithJournal),
                new SettlementReconciliationResponse.CaptureJournal(journalWithoutAttempt, missingAttempt)));
        when(payment.existingAttemptIds(any())).thenReturn(Set.of(capturedWithJournal));

        ReconciliationFindingService service = new ReconciliationFindingService(
                findings, orderRefunds, payment, settlement, clock);

        assertThat(service.scan()).isEqualTo(5);

        ArgumentCaptor<ReconciliationDrift> captor = ArgumentCaptor.forClass(ReconciliationDrift.class);
        verify(findings, times(5)).upsert(captor.capture(), any());
        assertThat(captor.getAllValues()).containsExactlyInAnyOrder(
                new ReconciliationDrift("ORDER_REFUND_PAYMENT_JOURNAL_MISMATCH", "ORDER_REFUND",
                        mismatchedAmount.toString()),
                new ReconciliationDrift("ORDER_REFUND_PAYMENT_JOURNAL_MISMATCH", "ORDER_REFUND",
                        mismatchedSeller.toString()),
                new ReconciliationDrift("ORDER_REFUND_PAYMENT_JOURNAL_MISMATCH", "ORDER_REFUND",
                        missingJournal.toString()),
                new ReconciliationDrift("CAPTURE_WITHOUT_SETTLEMENT_JOURNAL", "PAYMENT_ATTEMPT",
                        capturedWithoutJournal.toString()),
                new ReconciliationDrift("SETTLEMENT_JOURNAL_WITHOUT_PAYMENT_ATTEMPT", "SETTLEMENT_JOURNAL",
                        journalWithoutAttempt.toString()));
    }
}

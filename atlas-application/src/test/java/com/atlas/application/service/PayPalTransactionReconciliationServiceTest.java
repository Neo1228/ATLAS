package com.atlas.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.atlas.payment.dto.response.PayPalReportMatchResponse;
import com.atlas.payment.provider.PayPalReconciliationProvider;
import com.atlas.payment.provider.paypal.PayPalTransactionPage;
import com.atlas.payment.service.PayPalReportMatchQueryService;
import com.atlas.settlement.service.SettlementReconciliationQuery;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PayPalTransactionReconciliationServiceTest {
    private final PayPalReconciliationProvider paypal = mock(PayPalReconciliationProvider.class);
    private final PayPalReportMatchQueryService paymentFacts = mock(PayPalReportMatchQueryService.class);
    private final SettlementReconciliationQuery settlementFacts = mock(SettlementReconciliationQuery.class);
    private final PayPalTransactionReconciliationService service =
            new PayPalTransactionReconciliationService(paypal, paymentFacts, settlementFacts);

    @Test
    void exactProviderIdAndAmountCurrencyNeedPaymentAndJournalFactsToMatch() {
        UUID attemptId = UUID.randomUUID();
        var transaction = row("CAPTURE-1", "12.34", "USD");
        var candidate = new PayPalReportMatchResponse.Candidate("CAPTURE-1",
                PayPalReportMatchResponse.Kind.CAPTURE, true, "CAPTURE-1", 1_234L, "USD", attemptId);
        when(paymentFacts.findByRecordIds(Set.of("CAPTURE-1"))).thenReturn(List.of(candidate));
        when(settlementFacts.captureSourcesWithJournal(Set.of(attemptId))).thenReturn(Set.of(attemptId));
        when(settlementFacts.refundSourcesWithJournal(Set.of())).thenReturn(Set.of());

        var result = service.classify(List.of(transaction), 1);

        assertThat(result.matchedRows()).isEqualTo(1);
        assertThat(result.rows()).singleElement().satisfies(row -> {
            assertThat(row.disposition()).isEqualTo(PayPalTransactionReconciliationService.Disposition.MATCHED);
            assertThat(row.reason()).isEqualTo("EXACT_PROVIDER_FACT_AND_JOURNAL_MATCH");
        });
        verify(paymentFacts).findByRecordIds(Set.of("CAPTURE-1"));
        verify(settlementFacts).captureSourcesWithJournal(Set.of(attemptId));
        verify(settlementFacts).refundSourcesWithJournal(Set.of());
        verifyNoMoreInteractions(paymentFacts, settlementFacts);
    }

    @Test
    void unknownIdsAndFactMismatchesRemainUnmatchedOrReviewWithoutLedgerWrites() {
        when(paymentFacts.findByRecordIds(Set.of("UNKNOWN", "CAPTURE-2"))).thenReturn(List.of(
                new PayPalReportMatchResponse.Candidate("CAPTURE-2", PayPalReportMatchResponse.Kind.CAPTURE,
                        true, "CAPTURE-2", 1_234L, "USD", UUID.randomUUID())));
        when(settlementFacts.captureSourcesWithJournal(anyCollection()))
                .thenReturn(Set.of());
        when(settlementFacts.refundSourcesWithJournal(anyCollection()))
                .thenReturn(Set.of());

        var result = service.classify(List.of(row("UNKNOWN", "1.00", "USD"),
                row("CAPTURE-2", "12.35", "USD")), 1);

        assertThat(result.unmatchedRows()).isEqualTo(1);
        assertThat(result.mismatchedRows()).isEqualTo(1);
        assertThat(result.rows()).extracting(PayPalTransactionReconciliationService.RowResult::reason)
                .containsExactly("EXACT_PROVIDER_ID_MAPPING_NOT_FOUND", "PAYMENT_STATUS_AMOUNT_OR_CURRENCY_MISMATCH");
        verify(paymentFacts).findByRecordIds(Set.of("UNKNOWN", "CAPTURE-2"));
        verify(settlementFacts).captureSourcesWithJournal(anyCollection());
        verify(settlementFacts).refundSourcesWithJournal(anyCollection());
        verifyNoMoreInteractions(paymentFacts, settlementFacts);
    }

    @Test
    void matchingPaymentWithoutJournalIsReportedAndNotPosted() {
        UUID attemptId = UUID.randomUUID();
        when(paymentFacts.findByRecordIds(Set.of("CAPTURE-3"))).thenReturn(List.of(
                new PayPalReportMatchResponse.Candidate("CAPTURE-3", PayPalReportMatchResponse.Kind.CAPTURE,
                        true, "CAPTURE-3", 1_234L, "USD", attemptId)));
        when(settlementFacts.captureSourcesWithJournal(Set.of(attemptId))).thenReturn(Set.of());
        when(settlementFacts.refundSourcesWithJournal(Set.of())).thenReturn(Set.of());

        var result = service.classify(List.of(row("CAPTURE-3", "12.34", "USD")), 1);

        assertThat(result.rows()).singleElement().satisfies(row -> {
            assertThat(row.disposition()).isEqualTo(PayPalTransactionReconciliationService.Disposition.MISMATCH);
            assertThat(row.reason()).isEqualTo("SETTLEMENT_JOURNAL_SOURCE_MISSING");
        });
        verify(paymentFacts).findByRecordIds(Set.of("CAPTURE-3"));
        verify(settlementFacts).captureSourcesWithJournal(Set.of(attemptId));
        verify(settlementFacts).refundSourcesWithJournal(Set.of());
        verifyNoMoreInteractions(paymentFacts, settlementFacts);
    }

    @Test
    void pageLoopStopsOnlyAfterProviderMarksLastPage() {
        Instant start = Instant.parse("2026-11-29T00:00:00Z");
        Instant end = Instant.parse("2026-11-30T00:00:00Z");
        when(paypal.searchTransactions(start, end, 1)).thenReturn(new PayPalTransactionPage(List.of(), 1, 500, true));
        when(paypal.searchTransactions(start, end, 2)).thenReturn(new PayPalTransactionPage(List.of(), 2, 500, false));
        when(paymentFacts.findByRecordIds(Set.of())).thenReturn(List.of());
        when(settlementFacts.captureSourcesWithJournal(Set.of())).thenReturn(Set.of());
        when(settlementFacts.refundSourcesWithJournal(Set.of())).thenReturn(Set.of());

        var result = service.reconcile(start, end);

        assertThat(result.pages()).isEqualTo(2);
        assertThat(result.providerRows()).isZero();
        verify(paypal).searchTransactions(start, end, 1);
        verify(paypal).searchTransactions(start, end, 2);
        verifyNoMoreInteractions(paypal);
    }

    private static PayPalTransactionPage.PayPalTransactionRecord row(String id, String amount, String currency) {
        return new PayPalTransactionPage.PayPalTransactionRecord(id, "S", "T0006", new BigDecimal(amount), currency);
    }
}

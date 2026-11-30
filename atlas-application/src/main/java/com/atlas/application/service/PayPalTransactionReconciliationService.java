package com.atlas.application.service;

import com.atlas.payment.dto.response.PayPalReportMatchResponse;
import com.atlas.payment.provider.PayPalReconciliationProvider;
import com.atlas.payment.provider.paypal.PayPalTransactionPage;
import com.atlas.payment.service.PayPalReportMatchQuery;
import com.atlas.settlement.service.SettlementReconciliationQuery;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** Compares provider facts with payment and journal facts; it is intentionally read-only. */
@Service
@ConditionalOnProperty(name = "atlas.payment.provider", havingValue = "paypal")
public class PayPalTransactionReconciliationService {
    private static final int MAX_PAGES = 1_000;

    private final PayPalReconciliationProvider paypal;
    private final PayPalReportMatchQuery paymentFacts;
    private final SettlementReconciliationQuery settlementFacts;

    public PayPalTransactionReconciliationService(PayPalReconciliationProvider paypal,
            PayPalReportMatchQuery paymentFacts, SettlementReconciliationQuery settlementFacts) {
        this.paypal = Objects.requireNonNull(paypal);
        this.paymentFacts = Objects.requireNonNull(paymentFacts);
        this.settlementFacts = Objects.requireNonNull(settlementFacts);
    }

    public ReconciliationResult reconcile(Instant start, Instant end) {
        return reconcile(start, end, () -> { });
    }

    public ReconciliationResult reconcile(Instant start, Instant end, Runnable leaseHeartbeat) {
        if (start == null || end == null || !start.isBefore(end)) {
            throw new IllegalArgumentException("A bounded reconciliation interval is required");
        }
        Objects.requireNonNull(leaseHeartbeat);
        List<PayPalTransactionPage.PayPalTransactionRecord> transactions = new ArrayList<>();
        int pageNumber = 1;
        while (true) {
            if (pageNumber > MAX_PAGES) throw new IllegalStateException("PayPal Transaction Search page limit exceeded");
            PayPalTransactionPage page = paypal.searchTransactions(start, end, pageNumber);
            if (page.page() != pageNumber || page.pageSize() != 500) {
                throw new IllegalStateException("PayPal Transaction Search returned an unexpected page contract");
            }
            transactions.addAll(page.transactions());
            leaseHeartbeat.run();
            if (!page.hasMore()) break;
            pageNumber++;
        }
        return classify(transactions, pageNumber);
    }

    ReconciliationResult classify(List<PayPalTransactionPage.PayPalTransactionRecord> transactions, int pageCount) {
        Set<String> providerIds = new HashSet<>();
        transactions.stream().map(PayPalTransactionPage.PayPalTransactionRecord::transactionId)
                .filter(id -> id != null && !id.isBlank()).forEach(providerIds::add);
        Map<String, List<PayPalReportMatchResponse.Candidate>> candidatesById = new HashMap<>();
        for (PayPalReportMatchResponse.Candidate candidate : paymentFacts.findByRecordIds(providerIds)) {
            candidatesById.computeIfAbsent(candidate.recordId(), ignored -> new ArrayList<>()).add(candidate);
        }
        List<PayPalReportMatchResponse.Candidate> candidates = candidatesById.values().stream()
                .flatMap(List::stream).toList();
        Set<UUID> captureIds = new HashSet<>();
        Set<UUID> refundIds = new HashSet<>();
        candidates.forEach(candidate -> {
            if (candidate.ledgerSourceId() == null) return;
            if (candidate.kind() == PayPalReportMatchResponse.Kind.CAPTURE) captureIds.add(candidate.ledgerSourceId());
            else refundIds.add(candidate.ledgerSourceId());
        });
        Set<UUID> journaledCaptures = settlementFacts.captureSourcesWithJournal(captureIds);
        Set<UUID> journaledRefunds = settlementFacts.refundSourcesWithJournal(refundIds);
        Map<String, Integer> occurrences = new HashMap<>();
        transactions.stream().map(PayPalTransactionPage.PayPalTransactionRecord::transactionId)
                .filter(id -> id != null && !id.isBlank()).forEach(id -> occurrences.merge(id, 1, Integer::sum));

        List<RowResult> rows = transactions.stream().map(transaction -> classify(transaction,
                candidatesById.getOrDefault(transaction.transactionId(), List.of()),
                journaledCaptures, journaledRefunds, occurrences.getOrDefault(transaction.transactionId(), 0))).toList();
        return new ReconciliationResult(transactions.size(), pageCount,
                (int) rows.stream().filter(row -> row.disposition() == Disposition.MATCHED).count(),
                (int) rows.stream().filter(row -> row.disposition() == Disposition.UNMATCHED).count(),
                (int) rows.stream().filter(row -> row.disposition() == Disposition.MISMATCH).count(), rows);
    }

    private static RowResult classify(PayPalTransactionPage.PayPalTransactionRecord transaction,
            List<PayPalReportMatchResponse.Candidate> candidates, Set<UUID> journaledCaptures,
            Set<UUID> journaledRefunds, int occurrences) {
        if (occurrences > 1) return result(transaction, Disposition.MISMATCH, "DUPLICATE_PROVIDER_TRANSACTION_ID");
        if (transaction.transactionId() == null || transaction.transactionId().isBlank() || candidates.isEmpty()) {
            return result(transaction, Disposition.UNMATCHED, "EXACT_PROVIDER_ID_MAPPING_NOT_FOUND");
        }
        if (candidates.size() != 1) return result(transaction, Disposition.MISMATCH, "AMBIGUOUS_EXACT_PROVIDER_ID");
        PayPalReportMatchResponse.Candidate candidate = candidates.getFirst();
        Long amountMinor = minorUnits(transaction.amount());
        if (!candidate.confirmed() || amountMinor == null || candidate.providerAmountMinor() == null
                || amountMinor.longValue() != candidate.providerAmountMinor()
                || candidate.providerCurrency() == null || transaction.currency() == null
                || !candidate.providerCurrency().equalsIgnoreCase(transaction.currency())) {
            return result(transaction, Disposition.MISMATCH, "PAYMENT_STATUS_AMOUNT_OR_CURRENCY_MISMATCH");
        }
        boolean journaled = candidate.ledgerSourceId() != null
                && (candidate.kind() == PayPalReportMatchResponse.Kind.CAPTURE
                        ? journaledCaptures.contains(candidate.ledgerSourceId())
                        : journaledRefunds.contains(candidate.ledgerSourceId()));
        return journaled ? result(transaction, Disposition.MATCHED, "EXACT_PROVIDER_FACT_AND_JOURNAL_MATCH")
                : result(transaction, Disposition.MISMATCH, "SETTLEMENT_JOURNAL_SOURCE_MISSING");
    }

    private static Long minorUnits(BigDecimal amount) {
        if (amount == null) return null;
        try {
            return amount.movePointRight(2).longValueExact();
        } catch (ArithmeticException invalidMinorUnitAmount) {
            return null;
        }
    }

    private static RowResult result(PayPalTransactionPage.PayPalTransactionRecord transaction,
            Disposition disposition, String reason) {
        return new RowResult(transaction.transactionId(), transaction.status(), transaction.eventCode(),
                transaction.amount(), transaction.currency(), disposition, reason);
    }

    public enum Disposition {
        MATCHED,
        UNMATCHED,
        MISMATCH
    }

    public record RowResult(String transactionId, String providerStatus, String eventCode, BigDecimal amount,
            String currency, Disposition disposition, String reason) { }

    public record ReconciliationResult(int providerRows, int pages, int matchedRows, int unmatchedRows,
            int mismatchedRows, List<RowResult> rows) {
        public ReconciliationResult {
            rows = List.copyOf(rows);
        }
    }
}

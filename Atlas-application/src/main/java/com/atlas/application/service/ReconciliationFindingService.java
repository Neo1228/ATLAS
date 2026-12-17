package com.atlas.application.service;

import com.atlas.application.dto.response.ReconciliationFindingResponse;
import com.atlas.application.exception.ApplicationException;
import com.atlas.application.persistence.projection.ReconciliationDrift;
import com.atlas.application.persistence.projection.ReconciliationFindingRow;
import com.atlas.application.repository.ReconciliationFindingRepository;
import com.atlas.order.dto.response.OrderRefundReconciliationResponse;
import com.atlas.order.service.OrderRefundReconciliationQueryService;
import com.atlas.payment.dto.response.PaymentReconciliationResponse;
import com.atlas.payment.service.PaymentReconciliationQueryService;
import com.atlas.settlement.dto.response.SettlementReconciliationResponse;
import com.atlas.settlement.service.SettlementReconciliationQuery;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 원장 드리프트 scan과 운영자 조회·해결. 자금 이동은 하지 않는다. */
@Service
public class ReconciliationFindingService {
    private static final int MAX_LIMIT = 100;
    private static final int MAX_NOTE_LENGTH = 512;

    private final ReconciliationFindingRepository findings;
    private final OrderRefundReconciliationQueryService orderRefunds;
    private final PaymentReconciliationQueryService paymentReconciliation;
    private final SettlementReconciliationQuery settlementReconciliation;
    private final Clock clock;
    private final Duration refundResultStaleAfter;

    public ReconciliationFindingService(
            ReconciliationFindingRepository findings,
            OrderRefundReconciliationQueryService orderRefunds,
            PaymentReconciliationQueryService paymentReconciliation,
            SettlementReconciliationQuery settlementReconciliation,
            Clock clock) {
        this(findings, orderRefunds, paymentReconciliation, settlementReconciliation, clock, Duration.ofMinutes(5));
    }

    @Autowired
    public ReconciliationFindingService(
            ReconciliationFindingRepository findings,
            OrderRefundReconciliationQueryService orderRefunds,
            PaymentReconciliationQueryService paymentReconciliation,
            SettlementReconciliationQuery settlementReconciliation,
            Clock clock,
            @Value("${atlas.reconciliation.refund-result.stale-after:PT5M}") Duration refundResultStaleAfter) {
        this.findings = Objects.requireNonNull(findings);
        this.orderRefunds = Objects.requireNonNull(orderRefunds);
        this.paymentReconciliation = Objects.requireNonNull(paymentReconciliation);
        this.settlementReconciliation = Objects.requireNonNull(settlementReconciliation);
        this.clock = Objects.requireNonNull(clock);
        if (refundResultStaleAfter == null || refundResultStaleAfter.isNegative() || refundResultStaleAfter.isZero()) {
            throw new IllegalArgumentException("Refund result stale threshold must be positive");
        }
        this.refundResultStaleAfter = refundResultStaleAfter;
    }

    /** 각 소유 module의 읽기 전용 계약으로 드리프트를 찾아 OPEN finding으로 upsert한다. 반복 실행해도 같은 unique key로 합쳐진다. */
    @Transactional
    public int scan() {
        Instant now = clock.instant();
        var drifts = findDrifts();
        for (var drift : drifts) {
            findings.upsert(drift, now);
        }
        return drifts.size();
    }

    private List<ReconciliationDrift> findDrifts() {
        List<ReconciliationDrift> drifts = new ArrayList<>();
        appendOrderRefundPaymentJournalMismatches(drifts);
        appendCapturesWithoutSettlementJournal(drifts);
        appendSettlementJournalsWithoutPaymentAttempt(drifts);
        appendRefundResultNotDelivered(drifts);
        appendRefundResultOrderMismatches(drifts);
        return drifts;
    }

    private void appendOrderRefundPaymentJournalMismatches(List<ReconciliationDrift> drifts) {
        List<OrderRefundReconciliationResponse.CompletedPaymentRefund> refunds =
                orderRefunds.completedPaymentRefunds();
        if (refunds.isEmpty()) return;
        Set<UUID> operationIds = refunds.stream()
                .map(OrderRefundReconciliationResponse.CompletedPaymentRefund::paymentRefundOperationId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Set<UUID> existingOperations = paymentReconciliation.existingRefundOperationIds(operationIds);
        List<OrderRefundReconciliationResponse.CompletedPaymentRefund> matchedRefunds = refunds.stream()
                .filter(refund -> refund.paymentRefundOperationId() != null
                        && existingOperations.contains(refund.paymentRefundOperationId()))
                .toList();
        if (matchedRefunds.isEmpty()) return;
        Set<UUID> refundIds = matchedRefunds.stream()
                .map(OrderRefundReconciliationResponse.CompletedPaymentRefund::refundId)
                .collect(Collectors.toSet());
        Map<UUID, SettlementReconciliationResponse.RefundJournal> journals = settlementReconciliation
                .refundJournals(refundIds).stream()
                .collect(Collectors.toMap(SettlementReconciliationResponse.RefundJournal::refundId,
                        journal -> journal, (first, ignored) -> first));
        for (OrderRefundReconciliationResponse.CompletedPaymentRefund refund : matchedRefunds) {
            SettlementReconciliationResponse.RefundJournal journal = journals.get(refund.refundId());
            boolean mismatch = journal == null
                    || journal.grossAmountWon() != refund.amountWon()
                    || (journal.sellerId() != null && !journal.sellerId().equals(refund.sellerId()));
            if (mismatch) {
                drifts.add(new ReconciliationDrift("ORDER_REFUND_PAYMENT_JOURNAL_MISMATCH", "ORDER_REFUND",
                        refund.refundId().toString()));
            }
        }
    }

    private void appendCapturesWithoutSettlementJournal(List<ReconciliationDrift> drifts) {
        Set<UUID> capturedAttempts = paymentReconciliation.capturedAttemptIdsWithOrder();
        if (capturedAttempts.isEmpty()) return;
        Set<UUID> journaledAttempts = settlementReconciliation.captureSourcesWithJournal(capturedAttempts);
        for (UUID attemptId : capturedAttempts) {
            if (!journaledAttempts.contains(attemptId)) {
                drifts.add(new ReconciliationDrift("CAPTURE_WITHOUT_SETTLEMENT_JOURNAL", "PAYMENT_ATTEMPT",
                        attemptId.toString()));
            }
        }
    }

    private void appendSettlementJournalsWithoutPaymentAttempt(List<ReconciliationDrift> drifts) {
        List<SettlementReconciliationResponse.CaptureJournal> journalSources =
                settlementReconciliation.captureJournalSources();
        if (journalSources.isEmpty()) return;
        Set<UUID> sourceAttemptIds = journalSources.stream()
                .map(SettlementReconciliationResponse.CaptureJournal::sourceAttemptId)
                .collect(Collectors.toSet());
        Set<UUID> existingAttempts = paymentReconciliation.existingAttemptIds(sourceAttemptIds);
        for (SettlementReconciliationResponse.CaptureJournal journal : journalSources) {
            if (!existingAttempts.contains(journal.sourceAttemptId())) {
                drifts.add(new ReconciliationDrift("SETTLEMENT_JOURNAL_WITHOUT_PAYMENT_ATTEMPT",
                        "SETTLEMENT_JOURNAL", journal.journalId().toString()));
            }
        }
    }

    private void appendRefundResultNotDelivered(List<ReconciliationDrift> drifts) {
        List<UUID> stale = paymentReconciliation.staleRefundResultOutboxIds(
                clock.instant().minus(refundResultStaleAfter));
        for (UUID operationId : stale) {
            drifts.add(new ReconciliationDrift("REFUND_RESULT_EVENT_NOT_DELIVERED",
                    "PAYMENT_REFUND_OPERATION", operationId.toString()));
        }
    }

    private void appendRefundResultOrderMismatches(List<ReconciliationDrift> drifts) {
        List<PaymentReconciliationResponse.RefundResultDelivery> deliveries =
                paymentReconciliation.deliveredRefundResultDeliveries();
        if (deliveries.isEmpty()) return;
        Set<UUID> operationIds = deliveries.stream()
                .map(PaymentReconciliationResponse.RefundResultDelivery::refundOperationId)
                .collect(Collectors.toSet());
        Map<UUID, OrderRefundReconciliationResponse.PaymentRefundFact> facts =
                orderRefunds.paymentRefundFactsByOperationIds(operationIds);
        for (PaymentReconciliationResponse.RefundResultDelivery delivery : deliveries) {
            OrderRefundReconciliationResponse.PaymentRefundFact fact = facts.get(delivery.refundOperationId());
            boolean mismatch = fact == null
                    || fact.amountWon() != delivery.amountWon()
                    || !delivery.resultStatus().name().equals(fact.paymentStatus().name());
            if (mismatch) {
                drifts.add(new ReconciliationDrift("REFUND_RESULT_OUTBOX_ORDER_MISMATCH",
                        "PAYMENT_REFUND_OPERATION", delivery.refundOperationId().toString()));
            }
        }
    }

    @Transactional(readOnly = true)
    public ReconciliationFindingResponse.Page list(int limit, int offset) {
        if (limit < 1 || limit > MAX_LIMIT || offset < 0) {
            throw new ApplicationException(ApplicationException.Code.INVALID_REQUEST,
                    "Reconciliation finding page is invalid");
        }
        var items = findings.findPage(limit, offset).stream().map(ReconciliationFindingService::toDto).toList();
        return new ReconciliationFindingResponse.Page(items, limit, offset, findings.count());
    }

    @Transactional
    public ReconciliationFindingResponse.Finding resolve(UUID findingId, String actor, String note) {
        if (findingId == null || actor == null || actor.isBlank() || actor.length() > 128
                || note == null || note.isBlank() || note.length() > MAX_NOTE_LENGTH) {
            throw new ApplicationException(ApplicationException.Code.INVALID_REQUEST,
                    "Finding, operator, and resolution note are required");
        }
        ReconciliationFindingRow finding = findings.findOpenForUpdate(findingId)
                .orElseThrow(() -> new ApplicationException(ApplicationException.Code.CONFLICT,
                        "Reconciliation finding is not open"));
        Instant now = clock.instant();
        if (!findings.resolve(findingId, actor.trim(), note.trim(), now)) {
            throw new ApplicationException(ApplicationException.Code.CONFLICT,
                    "Reconciliation finding was resolved concurrently");
        }
        findings.recordResolutionAudit(findingId, actor.trim(), note.trim(), now);
        return new ReconciliationFindingResponse.Finding(finding.findingId(), finding.checkName(),
                finding.sourceType(), finding.sourceId(), finding.firstSeenAt(), now, "RESOLVED",
                actor.trim(), now, note.trim());
    }

    private static ReconciliationFindingResponse.Finding toDto(ReconciliationFindingRow row) {
        return new ReconciliationFindingResponse.Finding(row.findingId(), row.checkName(), row.sourceType(),
                row.sourceId(), row.firstSeenAt(), row.lastSeenAt(), row.status(), row.resolvedBy(),
                row.resolvedAt(), row.resolutionNote());
    }
}

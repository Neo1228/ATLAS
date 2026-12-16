package com.atlas.settlement.service.impl;

import com.atlas.settlement.dto.response.SettlementReconciliationResponse;
import com.atlas.settlement.repository.SettlementReconciliationRepository;
import com.atlas.settlement.service.SettlementReconciliationQuery;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** {@link SettlementReconciliationQuery} 구현. 읽기 전용 트랜잭션으로 원장 소스를 조회한다. */
@Service
public class SettlementReconciliationQueryImpl implements SettlementReconciliationQuery {
    private final SettlementReconciliationRepository repository;

    public SettlementReconciliationQueryImpl(SettlementReconciliationRepository repository) {
        this.repository = Objects.requireNonNull(repository);
    }

    @Override
    @Transactional(readOnly = true)
    public Set<UUID> captureSourcesWithJournal(Collection<UUID> attemptIds) {
        return repository.captureSourcesWithJournal(attemptIds);
    }

    @Override
    @Transactional(readOnly = true)
    public Set<UUID> refundSourcesWithJournal(Collection<UUID> refundIds) {
        return repository.refundSourcesWithJournal(refundIds);
    }

    @Override
    @Transactional(readOnly = true)
    public List<SettlementReconciliationResponse.RefundJournal> refundJournals(Collection<UUID> refundIds) {
        return repository.findRefundJournals(refundIds).stream()
                .map(journal -> new SettlementReconciliationResponse.RefundJournal(
                        journal.refundId(), journal.grossAmountWon(), journal.sellerId()))
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<SettlementReconciliationResponse.CaptureJournal> captureJournalSources() {
        return repository.findCaptureJournalSources().stream()
                .map(journal -> new SettlementReconciliationResponse.CaptureJournal(
                        journal.journalId(), journal.sourceAttemptId()))
                .toList();
    }
}

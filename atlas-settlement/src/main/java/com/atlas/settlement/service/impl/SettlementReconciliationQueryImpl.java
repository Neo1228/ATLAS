package com.atlas.settlement.service.impl;

import com.atlas.settlement.repository.SettlementReconciliationRepository;
import com.atlas.settlement.service.SettlementReconciliationQuery;
import java.util.Collection;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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
}

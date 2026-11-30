package com.atlas.settlement.service;

import java.util.Collection;
import java.util.Set;
import java.util.UUID;

/** Read-only ledger source lookup for provider reconciliation. */
public interface SettlementReconciliationQuery {
    Set<UUID> captureSourcesWithJournal(Collection<UUID> attemptIds);

    Set<UUID> refundSourcesWithJournal(Collection<UUID> refundIds);
}

package com.atlas.settlement.service;

import java.util.Collection;
import java.util.Set;
import java.util.UUID;

/** provider 대조용 읽기 전용 원장 소스 조회. */
public interface SettlementReconciliationQuery {
    Set<UUID> captureSourcesWithJournal(Collection<UUID> attemptIds);

    Set<UUID> refundSourcesWithJournal(Collection<UUID> refundIds);
}

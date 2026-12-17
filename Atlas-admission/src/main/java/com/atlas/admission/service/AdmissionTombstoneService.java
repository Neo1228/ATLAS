package com.atlas.admission.service;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** 종료된 admission ticket(tombstone) 정리 계약. 주문 참조 확인은 호출자가 order 계약으로 수행한다(ADR-0217). */
public interface AdmissionTombstoneService {
    List<UUID> candidates(Instant createdBefore, int limit);

    /** 후보 조건을 다시 확인해 지운다. 반환값은 삭제한 수. */
    int delete(Collection<UUID> ticketIds);
}

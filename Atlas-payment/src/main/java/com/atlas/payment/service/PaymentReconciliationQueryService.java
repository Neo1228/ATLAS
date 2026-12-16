package com.atlas.payment.service;

import java.util.Collection;
import java.util.Set;
import java.util.UUID;

/** 원장 드리프트 대사가 쓰는 payment 소유 row 읽기 전용 계약. */
public interface PaymentReconciliationQueryService {
    Set<UUID> existingRefundOperationIds(Collection<UUID> refundOperationIds);

    Set<UUID> capturedAttemptIdsWithOrder();

    Set<UUID> existingAttemptIds(Collection<UUID> attemptIds);
}

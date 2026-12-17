package com.atlas.payment.service;

import java.time.Duration;
import java.util.UUID;

/**
 * 환불 결과 event outbox를 관리한다. 결과는 payment transaction에서 저장하고,
 * relay가 lease를 잡아 publisher로 내보낸 뒤에만 전달 완료로 표시한다.
 */
public interface PaymentRefundResultOutboxService {
    int relay(int batchSize, Duration leaseDuration, PaymentRefundResultEventPublisher publisher);

    void markDone(UUID refundOperationId);

    long pendingCount();

    double oldestPendingAgeSeconds();
}

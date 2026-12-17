package com.atlas.order.service;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/**
 * 환불 provider 실행 event outbox를 관리한다. 명령은 주문 DB transaction에서 저장하고,
 * relay가 lease를 잡아 publisher로 내보낸 뒤에만 전달 완료로 표시한다.
 */
public interface RefundPaymentOutboxService {
    boolean enabled();

    boolean enqueue(UUID refundId, UUID paymentOperationId, UUID orderId, UUID checkoutId, long amountWon,
            String paymentIdempotencyKey, Instant now);

    int relay(int batchSize, Duration leaseDuration, RefundPaymentEventPublisher publisher);

    void markDone(UUID refundId);

    long pendingCount();

    double oldestPendingAgeSeconds();
}

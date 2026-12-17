package com.atlas.order.service;

import java.util.UUID;

/**
 * 환불 요청 transaction이 주문 경계에만 머물도록 payment operation 준비와 settlement 예약을
 * 별도 단계로 실행한다. 결과 outbox가 켜진 환경에서만 동작한다.
 */
public interface RefundPaymentPreparationService {
    boolean enabled();

    boolean prepare(UUID refundId);

    int resumePending(int limit);

    long pendingCount();

    double oldestPendingAgeSeconds();
}

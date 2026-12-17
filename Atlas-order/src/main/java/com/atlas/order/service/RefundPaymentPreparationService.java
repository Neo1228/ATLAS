package com.atlas.order.service;

import java.util.UUID;

/**
 * 환불 요청 transaction이 주문 경계에만 머물도록 payment operation 준비와 settlement 예약을
 * 별도 단계로 실행한다. 준비 행은 요청 transaction이 항상 남긴다.
 */
public interface RefundPaymentPreparationService {
    boolean prepare(UUID refundId);

    int resumePending(int limit);

    long pendingCount();

    double oldestPendingAgeSeconds();
}

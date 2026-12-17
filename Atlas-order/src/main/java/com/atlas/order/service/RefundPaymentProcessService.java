package com.atlas.order.service;

import com.atlas.order.model.OrderRefundPaymentStatus;
import java.time.Instant;
import java.util.UUID;

/**
 * 환불 결제 결과를 도메인별 local transaction 단계로 적용하는 영속 process manager 계약이다.
 *
 * <p>환불 요청이 lease와 단계 상태를 소유하고 재고 복원, 정산 환불 기록, 환불 상태 갱신,
 * 결제 owner 적용을 각자의 계약 호출로 실행한다.
 */
public interface RefundPaymentProcessService {
    boolean enabled();

    void schedule(UUID refundId, UUID paymentOperationId, OrderRefundPaymentStatus outcome, Instant now);

    boolean process(UUID refundId);

    int resumePending(int limit);

    long pendingCount();
}

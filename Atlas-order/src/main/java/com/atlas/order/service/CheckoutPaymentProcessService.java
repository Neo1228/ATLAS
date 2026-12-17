package com.atlas.order.service;

import com.atlas.order.model.PaymentProcessOutcome;
import java.time.Instant;
import java.util.UUID;

/**
 * checkout 결제 결과를 도메인별 local transaction 단계로 적용하는 영속 process manager 계약이다.
 *
 * <p>주문 경계가 단계와 lease, 재시도 상태를 소유하고 settlement, inventory, catalog coupon,
 * payment 공개 계약을 각자의 transaction에서 호출한다.
 */
public interface CheckoutPaymentProcessService {
    boolean enabled();

    void schedule(UUID checkoutId, UUID attemptId, PaymentProcessOutcome outcome, Instant now);

    boolean process(UUID checkoutId);

    int resumePending(int limit);

    long pendingCount();
}

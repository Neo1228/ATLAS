package com.atlas.order.service;

import com.atlas.order.model.PaymentProcessOutcome;
import java.time.Instant;
import java.util.UUID;

/**
 * 주문 결제 결과를 도메인별 local transaction 단계로 적용하는 영속 process manager 계약이다.
 *
 * <p>order 모듈이 단계와 retry 상태를 소유하고, settlement·inventory·payment·admission 공개 계약은
 * 각자의 transaction에서 호출한다. 같은 단계는 lease와 멱등 계약으로 반복 실행할 수 있다.
 */
public interface OrderPaymentProcessService {
    boolean enabled();

    void schedule(UUID orderId, UUID attemptId, PaymentProcessOutcome outcome, boolean campaign, Instant now);

    /** lease를 잡은 뒤 아직 끝나지 않은 단계를 순서대로 실행한다. 다른 작업자가 lease를 잡았으면 false. */
    boolean process(UUID orderId);

    /** due 시각이 지난 PENDING process를 제한 개수만큼 재개한다. */
    int resumePending(int limit);

    long pendingCount();
}

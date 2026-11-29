package com.atlas.application.service.payout;

import com.atlas.settlement.model.PayoutDispatchRecord;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 지급 dispatch 행의 나이 한도. worker의 검토 판단과 운영자 requeue 거절이 같은 값을 쓴다(ADR-0118 결정 3, 7).
 *
 * <ul>
 *   <li>PayPal 배치가 있음: {@code max-waiting-age}(배치 결과를 기다리는 한도)</li>
 *   <li>배치가 없고 PayPal에 넘겼을 수 있음: {@code max-unknown-age}(29일, {@code sender_batch_id} 30일 중복 창, ADR-0057)</li>
 *   <li>넘기기 전: {@code max-hold-age}(60일, 보류가 PayPal 분쟁 기간보다 길 수 있음)</li>
 * </ul>
 * 나이는 {@code first_enqueued_at}(승인 시각)부터 잰다. 운영자 requeue도 이 시각을 바꾸지 않는다. 넘기기 전 행에서는
 * 승인 때 고정한 환율 스냅샷의 나이이기도 하다(ADR-0030).
 */
@Component
@ConditionalOnProperty(prefix = "atlas.payment.paypal.payouts", name = "enabled", havingValue = "true")
public class PayoutDispatchAgeLimits {
    private final Duration maxUnknownAge;
    private final Duration maxWaitingAge;
    private final Duration maxHoldAge;

    public PayoutDispatchAgeLimits(
            @Value("${atlas.payment.paypal.payouts.worker.max-unknown-age:P29D}") Duration maxUnknownAge,
            @Value("${atlas.payment.paypal.payouts.worker.max-waiting-age:P60D}") Duration maxWaitingAge,
            @Value("${atlas.payment.paypal.payouts.worker.max-hold-age:P60D}") Duration maxHoldAge) {
        if (!positive(maxUnknownAge) || !positive(maxWaitingAge) || !positive(maxHoldAge)) {
            throw new IllegalArgumentException("Payout dispatch age limits must be positive");
        }
        this.maxUnknownAge = maxUnknownAge;
        this.maxWaitingAge = maxWaitingAge;
        this.maxHoldAge = maxHoldAge;
    }

    /**
     * 행이 한도에 닿았는지. {@code beforeHandoff}는 이번 처리에서 아직 PayPal 생성 요청 직전에 이르지 않았다는 뜻이다.
     * 저장된 행만 보는 호출자는 {@code !record.mayHaveReachedProvider()}를 넘긴다.
     */
    public boolean exceeded(PayoutDispatchRecord record, boolean beforeHandoff, Instant now) {
        Duration limit = record.providerBatchId() != null ? maxWaitingAge : beforeHandoff ? maxHoldAge : maxUnknownAge;
        return Duration.between(record.firstEnqueuedAt(), now).compareTo(limit) >= 0;
    }

    private static boolean positive(Duration duration) {
        return !duration.isNegative() && !duration.isZero();
    }
}

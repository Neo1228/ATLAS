package com.atlas.payment.service;

import com.atlas.payment.model.PaymentState;
import java.time.Duration;

/** 태그는 유한한 값만 전달한다. 신청자, 주문, 토큰, 외부 식별자는 관측 경계 밖에 둔다. */
public interface ApprovalObserver {
    enum Path { BUYER, EXPIRY, RECONCILE }
    enum Claim { ACQUIRED, TAKEN_OVER, BUSY, FENCED }

    default void claim(Claim result) { }
    default void dispatch(Path path, PaymentState outcome, Duration elapsed) { }
}

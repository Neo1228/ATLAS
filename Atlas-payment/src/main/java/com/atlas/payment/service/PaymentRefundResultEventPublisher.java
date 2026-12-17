package com.atlas.payment.service;

import com.atlas.payment.dto.response.PaymentRefundResultResponse;
import java.util.List;

/** 환불 결과 event 묶음을 payment DB 밖으로 내보낸다. 일부라도 실패하면 예외를 던져야 한다. */
public interface PaymentRefundResultEventPublisher {
    void publish(List<PaymentRefundResultResponse.Event> batch);
}

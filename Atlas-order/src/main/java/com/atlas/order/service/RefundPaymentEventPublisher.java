package com.atlas.order.service;

import com.atlas.order.dto.response.RefundResponse;


import java.util.List;

/** 환불 provider 실행 event 묶음을 order DB 밖으로 내보낸다. 일부라도 실패하면 예외를 던져야 한다. */
public interface RefundPaymentEventPublisher {
    void publish(List<RefundResponse.RefundEvent> batch);
}

package com.atlas.order.model;

/** 환불 provider 실행 outbox 행의 전달 상태. */
public enum RefundPaymentOutboxStatus {
    PENDING,
    PUBLISHED,
    DONE
}

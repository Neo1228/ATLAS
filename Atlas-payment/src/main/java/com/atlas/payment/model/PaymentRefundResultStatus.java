package com.atlas.payment.model;

/** 환불 결과 outbox가 발행하는 terminal 결과. PENDING과 UNKNOWN은 발행하지 않는다. */
public enum PaymentRefundResultStatus {
    COMPLETED,
    FAILED
}

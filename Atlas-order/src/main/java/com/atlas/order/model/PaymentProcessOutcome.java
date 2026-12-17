package com.atlas.order.model;

/** 결제 결과를 주문에 적용하는 process manager의 최종 목표 상태. */
public enum PaymentProcessOutcome {
    PAID,
    CANCELLED,
    FAILED,
    EXPIRED;

    public OrderState targetState() {
        return switch (this) {
            case PAID -> OrderState.PAID;
            case CANCELLED -> OrderState.CANCELLED;
            case FAILED -> OrderState.FAILED;
            case EXPIRED -> OrderState.EXPIRED;
        };
    }
}

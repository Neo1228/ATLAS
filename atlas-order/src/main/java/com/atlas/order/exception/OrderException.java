package com.atlas.order.exception;

import java.util.Objects;

public final class OrderException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public enum Code {
        NOT_FOUND,
        SHIPMENT_NOT_FOUND,
        CONFLICT,
        INVALID_REQUEST,
        RETURN_WINDOW_EXPIRED,
        INVENTORY_UNAVAILABLE,
        /** 구매자가 정한 지출 상한을 넘는 checkout(ADR-0109). */
        SPENDING_CAP_EXCEEDED
    }

    private final Code code;

    public OrderException(Code code, String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
    }

    public OrderException(Code code, String message, Throwable cause) {
        super(message, cause);
        this.code = Objects.requireNonNull(code, "code");
    }

    private OrderException(Code code, String message, boolean writableStackTrace) {
        super(message, null, true, writableStackTrace);
        this.code = Objects.requireNonNull(code, "code");
    }

    /** 재고 gate처럼 예상된 거절은 스택 추적 비용 없이 409로 변환한다. */
    public static OrderException conflictWithoutStackTrace(String message) {
        return new OrderException(Code.CONFLICT, message, false);
    }

    public Code code() {
        return code;
    }
}
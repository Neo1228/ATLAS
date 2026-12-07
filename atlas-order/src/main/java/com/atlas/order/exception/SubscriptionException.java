package com.atlas.order.exception;

public class SubscriptionException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    public enum Code {
        INVALID_REQUEST,
        NOT_FOUND,
        CONFLICT
    }

    private final Code code;

    public SubscriptionException(Code code, String message) {
        super(message);
        this.code = code;
    }

    public Code code() {
        return code;
    }
}

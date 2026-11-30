package com.atlas.admission.exception;

import java.util.Objects;

public final class AdmissionException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public enum Code {
        TICKET_NOT_FOUND,
        CHECKOUT_SLOT_UNAVAILABLE,
        IDEMPOTENCY_PAYLOAD_MISMATCH,
        LIVE_TICKET_LIMIT_REACHED,
        /** TTL 안에 승격될 수 없어 ticket을 발급하지 않았다. */
        QUEUE_FULL,
        /** hot SKU checkout에 필요한 ticket이 없다. */
        QUEUE_REQUIRED,
        /** ticket이 아직 slot을 얻지 못했다(대기 중). */
        QUEUE_WAITING,
        INVALID_REQUEST
    }

    private final Code code;
    private final long retryAfterSeconds;

    public AdmissionException(Code code, String message) {
        this(code, message, 0);
    }

    public AdmissionException(Code code, String message, long retryAfterSeconds) {
        super(message);
        this.code = Objects.requireNonNull(code, "code");
        this.retryAfterSeconds = Math.max(0, retryAfterSeconds);
    }

    public Code code() {
        return code;
    }

    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}

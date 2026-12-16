package com.atlas.ad.exception;

public class AdException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    public enum Code {
        CAMPAIGN_NOT_FOUND, CREATIVE_NOT_FOUND, INVALID_REQUEST, CAMPAIGN_NOT_ACTIVE,
        BUDGET_TOO_LOW, CAMPAIGN_ALREADY_STARTED, EVENT_CONFLICT, ATTRIBUTION_PAUSED
    }

    private final Code code;

    public AdException(Code code, String message) {
        super(message);
        this.code = code;
    }

    public Code code() {
        return code;
    }
}

package com.atlas.application.exception;

/** inbox 임대가 살아 있어 다른 소비자가 처리 중인 이벤트. DLQ 대상이 아니라 임대가 끝나기를 기다릴 대상이다(ADR-0169). */
public class EventInFlightException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public EventInFlightException(String message) {
        super(message);
    }
}

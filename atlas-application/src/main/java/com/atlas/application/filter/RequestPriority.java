package com.atlas.application.filter;

/** 요청 경로가 과부하에서 차지하는 처리 우선순위다. */
public enum RequestPriority {
    CRITICAL,
    HIGH,
    NORMAL,
    LOW,
    BACKGROUND;

    public boolean isBelowHigh() {
        return this == NORMAL || this == LOW || this == BACKGROUND;
    }
}

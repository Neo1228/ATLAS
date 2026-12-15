package com.atlas.application.model;

/** inbox에 이벤트를 청구한 결과(ADR-0169). */
public enum EventInboxClaim {
    /** 이 소비자가 처리권을 얻었다. 효과를 내고 {@code complete}를 불러야 한다. */
    CLAIMED,
    /** 이미 효과가 끝난 이벤트다. 건너뛴다. */
    DUPLICATE,
    /** 다른 소비자가 처리 중이고 임대가 살아 있다. 임대가 끝나거나 DONE이 될 때까지 기다려야 한다. */
    IN_FLIGHT
}

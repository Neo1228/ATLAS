package com.atlas.application.model;

/** {@code event_inbox.status}에 저장되는 행 상태(V42 CHECK 제약과 값 집합이 같다, ADR-0169). */
public enum EventInboxStatus {
    /** 어떤 소비자가 처리 중이다. 임대 기한을 넘기면 다른 소비자가 이어받는다. */
    CLAIMED,
    /** 효과가 끝났다. */
    DONE
}

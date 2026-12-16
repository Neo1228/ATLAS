package com.atlas.payment.service;

import java.time.Duration;

/** 주문 식별자와 환율을 제외한 환율 조회·고정 관측 계약. */
public interface FxQuoteObserver {
    FxQuoteObserver NONE = new FxQuoteObserver() { };

    enum Route { LOCAL, SHARED, REFRESH }
    enum Decision { FRESH, STALE, EXPIRED, UNPROVEN }
    enum Write { APPLIED, LOST, ERROR }
    enum Wait { REFRESH_LOCK, DB, DELEGATE, ATTEMPT_LOCK }
    enum Snapshot { FIXED, REUSED, BLOCKED }

    default void decision(Route route, Decision result, Duration age) { }
    default void sharedWrite(Write result) { }
    default void waitTime(Wait stage, Duration elapsed) { }
    default void snapshot(Snapshot result) { }

    /** 관측기 장애는 결제의 성공·실패를 바꾸지 않는다. */
    static void observe(Runnable callback) {
        try {
            callback.run();
        } catch (RuntimeException ignored) {
            // 계측 실패를 다시 같은 관측기로 보고하지 않는다.
        }
    }
}

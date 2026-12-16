package com.atlas.order.service;

/** 요청 키·구매자·실패 코드 없이 구독 쓰기 경계만 관찰한다. */
public interface SubscriptionTransitionObserver {
    void parentAcquired(long elapsedNanos);

    void transition(String operation, String outcome);

    void mismatch();
}

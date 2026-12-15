package com.atlas.order.service;

/** 만료 sweep advisory lock의 획득·skip 누적 횟수를 모듈 밖에 노출하는 읽기 계약. */
public interface ExpirySweepLockStatistics {

    long acquiredCount();

    long skippedCount();
}

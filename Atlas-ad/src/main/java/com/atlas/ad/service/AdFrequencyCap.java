package com.atlas.ad.service;

import java.time.Duration;

/**
 * 캠페인·사용자 빈도 제한(슬라이딩 윈도)을 인스턴스 경계에서 공유하는 계약이다.
 * 구현은 Redis provider가 맡고, Atlas-ad는 저장소 세부에 의존하지 않는다.
 */
public interface AdFrequencyCap {
    /** 예약 슬롯이 남으면 bidId를 기록하고 true를 돌려준다. */
    boolean tryReserve(String key, String bidId, Duration window, int limit);

    /** 입찰이 패배·만료·중복으로 끝나면 예약 슬롯을 해제한다. */
    void release(String key, String bidId);
}

package com.atlas.ad.service;

import com.atlas.ad.dto.request.AdRequest;
import com.atlas.ad.dto.response.AdResponse;
import com.atlas.ad.model.AdAttributionCheck;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** 매체의 OpenRTB 입찰 요청과 노출·클릭·전환 이벤트를 처리하는 계약. */
public interface AdServingService {
    /** 입찰하지 않으면 {@code null}. 호출자는 204 No Content로 응답한다. */
    AdResponse.OpenRtbBid bid(AdRequest.OpenRtbBid request);
    List<AdResponse.BidOutcome> applyAuctionResults(AdRequest.AuctionResults request);
    AdResponse.EventResult collectEvent(AdRequest.Event request);
    /** 만료된 입찰 예약을 회수하고 해제한 건수를 돌려준다. */
    int expireDue();

    /** 클릭·PAID 주문 항목 attribution token이 일치하는 전환을 서버에서 멱등 기록한다. */
    int reconcileConversions();

    /** 완료된 환불을 원 전환의 불변 가치에 대한 보정(RETRACT)으로 멱등 기록한다. */
    int reconcileConversionAdjustments();

    /** 전환과 보정의 성공·미결·실패 범위를 각각 기록한다. */
    AdResponse.CloseReport reconcileForClose();

    /** 저장 주문·항목·보정 출처를 읽기 전용으로 대조한다. 원문 ID와 token은 반환하지 않는다. */
    Map<AdAttributionCheck, Long> auditConversionAttribution();

    /** UTC 날짜 하루의 캠페인별 전환 가치·건수를 고정 스냅숏으로 멱등 캡처한다. */
    int captureConversionDailySnapshot(LocalDate day);
}

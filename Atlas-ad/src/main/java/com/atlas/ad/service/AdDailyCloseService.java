package com.atlas.ad.service;

import com.atlas.ad.dto.response.AdResponse.CloseReport;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** 스케줄러의 마감 계약. 전환·보정 실행과 최초 확정은 서로 다른 트랜잭션이다. */
public interface AdDailyCloseService {
    int closeDueThrough(LocalDate through, CloseReport report);

    int captureConversionDailySnapshot(LocalDate day);

    boolean resumeClose(UUID campaignId, LocalDate day, long expectedGeneration);

    /** 거래 커밋 뒤 해당 전환이 속한 마감의 재점검을 앞당긴다. */
    void requestAudit(List<String> conversionEventIds);
}

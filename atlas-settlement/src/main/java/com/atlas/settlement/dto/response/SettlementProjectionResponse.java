package com.atlas.settlement.dto.response;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** 정산 조회 투영(ADR-0167)의 응답 묶음: 판매자 잔액, 기간 합계, 이벤트 묶음 적용 결과. */
public final class SettlementProjectionResponse {
    private SettlementProjectionResponse() {
    }

    /** 투영 잔액. {@code lastEventSeq}는 적용한 가장 큰 원본 이벤트 순번이라 조회 시점의 투영 지연을 가늠하는 값이다. */
    public record Balance(UUID sellerId, long payableWon, long reserveWon, long feeWon, long lastEventSeq,
            Instant lastRecordedAt) {
    }

    /** UTC 날짜 [from, to] 안의 투영 합계. */
    public record Period(UUID sellerId, LocalDate from, LocalDate to, long entryCount, long payableWon,
            long reserveWon, long feeWon, List<AccountTotal> accounts) {
    }

    public record AccountTotal(String accountCode, String entrySide, long amountWon, long entryCount) {
    }

    /**
     * 이벤트 묶음 한 개의 적용 결과. 소비자가 metric으로 옮긴다. {@code oldestOccurredAt}은 항목을 적용한 단계(flush)마다 그
     * 단계에서 새로 적용된 항목 중 가장 오래된 발생 시각이다. 중복 재전달만 있던 단계는 담지 않는다.
     */
    public record Batch(int applied, int duplicates, int matched, int drifted, List<Instant> oldestOccurredAt) {
    }
}

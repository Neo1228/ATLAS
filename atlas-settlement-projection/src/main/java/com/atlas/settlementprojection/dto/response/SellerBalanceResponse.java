package com.atlas.settlementprojection.dto.response;

import java.time.Instant;
import java.util.UUID;

/** 투영 잔액. {@code lastEventSeq}는 적용한 가장 큰 원본 이벤트 순번이라 조회 시점의 투영 지연을 가늠하는 값이다. */
public record SellerBalanceResponse(UUID sellerId, long payableWon, long reserveWon, long feeWon, long lastEventSeq,
        Instant lastRecordedAt) { }

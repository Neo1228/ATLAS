package com.atlas.settlement.persistence.projection;

import java.util.UUID;

/** 한 판매자의 이벤트 구간 대사 값: 항목 수, 부호 있는 금액 합(대변 +, 차변 -), 항목 hash 의 xor. */
public record SettlementEntryChecksum(UUID sellerId, long entryCount, long signedAmountWon, long entryHash) { }

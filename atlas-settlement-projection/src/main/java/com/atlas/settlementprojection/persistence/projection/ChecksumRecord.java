package com.atlas.settlementprojection.persistence.projection;

/** 투영 표에서 같은 식으로 계산한 대사 값(항목 수, 부호 있는 금액 합, 항목 hash xor). */
public record ChecksumRecord(long entryCount, long signedAmountWon, long entryHash) { }

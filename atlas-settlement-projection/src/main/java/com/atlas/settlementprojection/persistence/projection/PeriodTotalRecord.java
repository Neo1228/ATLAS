package com.atlas.settlementprojection.persistence.projection;

/** 기간 안 (계정, 차대)별 금액 합과 항목 수. */
public record PeriodTotalRecord(String accountCode, String entrySide, long amountWon, long entryCount) { }

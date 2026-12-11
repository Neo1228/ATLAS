package com.atlas.settlementprojection.dto.response;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** UTC 날짜 [from, to] 안의 투영 합계. */
public record SellerPeriodResponse(UUID sellerId, LocalDate from, LocalDate to, long entryCount,
        long payableWon, long reserveWon, long feeWon, List<AccountTotal> accounts) {
    public record AccountTotal(String accountCode, String entrySide, long amountWon, long entryCount) {
    }
}

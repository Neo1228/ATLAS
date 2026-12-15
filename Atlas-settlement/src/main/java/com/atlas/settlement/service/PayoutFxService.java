package com.atlas.settlement.service;

import java.math.BigDecimal;
import java.time.LocalDate;

/** Seller KRW payable을 PayPal USD minor unit로 바꾸는 정산 규칙입니다. */
public interface PayoutFxService {
    Conversion convert(long amountWon, Quote quote);

    long usdCentsToWonCeiling(long usdCents, BigDecimal wonPerUsd);

    long usdAmountToWonCeiling(BigDecimal usdAmount, BigDecimal wonPerUsd);

    record Quote(BigDecimal wonPerUsd, String source, LocalDate asOfDate) { }

    record Conversion(BigDecimal fxRateWonPerUsd, String source, LocalDate asOfDate,
            long providerAmountMinor, long providerDebitBookValueWon, long fxRoundingExpenseWon) { }
}

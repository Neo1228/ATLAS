package com.atlas.payment.persistence.projection;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

/** DB에 공유된 환율 quote. 시각 판정은 이 행을 읽은 DB 시각(dbNow)을 기준으로 한다. */
public record SharedExchangeRateQuote(BigDecimal wonPerUsd, String source, LocalDate asOfDate,
        Instant fetchedAt, Instant retryNotBefore, Instant dbNow) {
}

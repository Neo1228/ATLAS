package com.atlas.ad.model;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 광고 금액의 정수 표현. 예산은 KRW 원, 입찰·과금은 micro-won(1원 = 1,000,000)이다.
 * CPM이 소수점을 가져도 노출당 비용을 정수로 정확히 계산하기 위해 원장 금액은 micro-won을 쓴다.
 */
public final class Money {
    public static final long MICROS_PER_WON = 1_000_000L;

    private Money() {
    }

    public static long parseCpmMicros(String value) {
        if (value == null || value.isBlank()) return 0;
        BigDecimal parsed = new BigDecimal(value.trim());
        if (parsed.signum() < 0 || parsed.scale() > 6) {
            throw new IllegalArgumentException("CPM must be non-negative with at most 6 decimals: " + value);
        }
        return parsed.movePointRight(6).setScale(0, RoundingMode.UNNECESSARY).longValueExact();
    }

    public static long impressionCostMicros(long cpmMicros) {
        return cpmMicros / 1_000L;
    }

    public static long microsToWon(long micros) {
        return micros / MICROS_PER_WON;
    }
}

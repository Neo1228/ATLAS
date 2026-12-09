package com.atlas.payment.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.payment.dto.response.FxResponse;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class FxConversionServiceTest {
    @Test
    void convertsKrwToUsdCentsUsingHalfUpAndReturnsTheRateSnapshot() {
        FxResponse.ExchangeRateQuote quote = new FxResponse.ExchangeRateQuote(
                new BigDecimal("1332.4"), "BOK_ECOS_731Y001_0000001", LocalDate.of(2026, 11, 13));
        FxConversionService service = new FxConversionService(() -> quote);

        FxResponse.FxConversion conversion = service.convertKrwToUsdCents(1_000);

        assertThat(conversion.usdCents()).isEqualTo(75);
        assertThat(conversion.quote()).isSameAs(quote);
        assertThat(FxConversionService.krwToUsdCents(1_000, new BigDecimal("1500"))).isEqualTo(67);
        assertThat(FxConversionService.krwToUsdCents(1, new BigDecimal("200"))).isEqualTo(1);
    }

    @Test
    void rejectsKrwAmountsThatRoundBelowOneUsdCent() {
        assertThatThrownBy(() -> FxConversionService.krwToUsdCents(1, new BigDecimal("201")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("USD 0.01");
    }

    /**
     * 환율 격자 x capture 금액 x 시드 고정 분할에서 환불 센트 합의 불변식을 확인한다. 환율 1332.4 한 값에서 재현한 마지막 센트
     * 결함(EXP-179)이 다른 환율·금액·분할에서도 없는지 본다. 수락된 환불의 센트는 1 이상이고(0센트는 PayPal 최소 단위 미만이라
     * 거절), 센트 합은 capture 를 넘지 않으며, 남은 원화 전액 환불은 항상 수락되어 합이 capture 원화·센트와 정확히 같아진다.
     */
    @Test
    void refundCentsNeverExceedCaptureAndTheRemainingWonAlwaysRefundsOverRateAndAmountGrid() {
        List<BigDecimal> rates = new ArrayList<>();
        for (BigDecimal rate = new BigDecimal("900"); rate.compareTo(new BigDecimal("1700")) <= 0;
                rate = rate.add(new BigDecimal("7.3"))) {
            rates.add(rate);
        }
        // numeric(20,10)에 저장되는 최대 소수 자릿수까지, 센트 경계에 가까운 값 포함
        for (String many : new String[] {"1332.4", "1327.123456789", "1499.9999999999", "900.0000000001",
                "1333.3333333333", "1234.5678901234", "1666.6666666667", "1000.0000000000"}) {
            rates.add(new BigDecimal(many));
        }
        long[] edges = {1, 2, 3, 5, 7, 10, 11, 99, 100, 667, 668, 1_000, 10_007, 49_999, 50_000};
        Random random = new Random(20261209L);
        int accepted = 0;
        int rejectedBelowMinimum = 0;
        int captures = 0;
        for (BigDecimal rate : rates) {
            List<Long> wons = new ArrayList<>();
            for (long edge : edges) wons.add(edge);
            for (int i = 0; i < 25; i++) wons.add(1L + random.nextInt(50_000));
            for (long captureWon : wons) {
                long captureCents;
                try {
                    captureCents = FxConversionService.krwToUsdCents(captureWon, rate);
                } catch (IllegalArgumentException belowOneCent) {
                    continue; // 0.01 USD 미만이라 capture 자체가 불가능한 금액
                }
                captures++;
                for (int split = 0; split < 6; split++) {
                    long refundedWon = 0;
                    long refundedCents = 0;
                    int parts = 1 + random.nextInt(6);
                    for (int part = 1; part <= parts; part++) {
                        boolean last = part == parts;
                        long remaining = captureWon - refundedWon;
                        if (remaining == 0) break;
                        long amount = last ? remaining : 1 + (long) random.nextInt((int) Math.max(1, remaining - 1));
                        long cents;
                        try {
                            cents = FxConversionService.refundCents(
                                    refundedWon + amount, captureWon, captureCents, refundedCents, rate);
                        } catch (IllegalArgumentException belowOneCent) {
                            cents = 0;
                        }
                        String context = "rate=%s capture=%d parts=%d part=%d amount=%d refundedWon=%d refundedCents=%d"
                                .formatted(rate.toPlainString(), captureWon, parts, part, amount, refundedWon,
                                        refundedCents);
                        if (cents <= 0) {
                            // 부분 환불이 0센트면 PayPal 최소 단위 미만으로 거절된다. 남은 원화 전액 환불은 거절되면 안 된다.
                            assertThat(amount == remaining).as("the refund that reaches the capture must not be rejected: "
                                    + context).isFalse();
                            rejectedBelowMinimum++;
                            continue;
                        }
                        accepted++;
                        refundedWon += amount;
                        refundedCents += cents;
                        assertThat(refundedCents).as("cents never exceed the capture: " + context)
                                .isLessThanOrEqualTo(captureCents);
                    }
                    assertThat(refundedWon).isEqualTo(captureWon);
                    assertThat(refundedCents).as("sum of refunded cents equals the captured cents: rate=%s capture=%d",
                            rate.toPlainString(), captureWon).isEqualTo(captureCents);
                }
            }
        }
        // 격자가 두 갈래(수락, 0센트 거절)를 모두 지나갔는지 확인해 빈 통과를 막는다.
        assertThat(captures).isGreaterThan(3_000);
        assertThat(accepted).isGreaterThan(10_000);
        assertThat(rejectedBelowMinimum).isPositive();
    }
}

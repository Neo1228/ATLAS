package com.atlas.settlement.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.settlement.service.PayoutFxService;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class PayoutFxServiceImplTest {
    private final PayoutFxService conversions = new PayoutFxServiceImpl();

    @Test
    void roundsUsdCentsUpAndBalancesSellerPrincipalWithExplicitRoundingExpense() {
        var quote = new PayoutFxService.Quote(new BigDecimal("1371.25"), "BOK_ECOS", LocalDate.parse("2026-10-31"));

        var result = conversions.convert(10_000, quote);

        assertThat(result.fxRateWonPerUsd()).isEqualByComparingTo("1371.25000000");
        assertThat(result.providerAmountMinor()).isEqualTo(730);
        assertThat(result.providerDebitBookValueWon()).isEqualTo(10_011);
        assertThat(result.fxRoundingExpenseWon()).isEqualTo(11);
        assertThat(result.providerDebitBookValueWon()).isEqualTo(10_000 + result.fxRoundingExpenseWon());
    }

    @Test
    void refusesPayoutsWhoseOneCentRoundingCostWouldExceedOnePercent() {
        var quote = new PayoutFxService.Quote(new BigDecimal("1371.25"), "BOK_ECOS", LocalDate.parse("2026-10-31"));

        assertThatThrownBy(() -> conversions.convert(1, quote))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("one percent");
    }

    @Test
    void convertsProviderFeeUsingTheFrozenRateAndRoundsPlatformCostUp() {
        assertThat(conversions.usdAmountToWonCeiling(new BigDecimal("0.25"), new BigDecimal("1371.25")))
                .isEqualTo(343);
    }

    /** 환율이 0 이하이면 0원으로 조용히 환산되지 않고 거절된다(나눗셈 오류로 새지도 않는다). */
    @Test
    void refusesPayoutQuotesWithAnUnusableRateOrSource() {
        LocalDate asOf = LocalDate.parse("2026-10-31");
        for (String rate : new String[] {"0", "-1371.25", "0.000000001"}) {
            assertThatThrownBy(() -> conversions.convert(10_000, new PayoutFxService.Quote(new BigDecimal(rate), "BOK_ECOS", asOf)))
                    .as("rate=%s", rate)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (String source : new String[] {"", "bad source", "x".repeat(33)}) {
            assertThatThrownBy(() -> conversions.convert(10_000,
                    new PayoutFxService.Quote(new BigDecimal("1371.25"), source, asOf)))
                    .as("source=%s", source)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(conversions.convert(10_000,
                new PayoutFxService.Quote(new BigDecimal("1371.25"), "x".repeat(32), asOf)).providerAmountMinor())
                .isEqualTo(730);
    }

    /** 센트 올림 비용은 판매자 지급액의 1%까지만 허용한다. 1% 정확히는 받고 한 원 초과는 거절한다. */
    @Test
    void roundingExpenseAtExactlyOnePercentIsAcceptedAndOneWonMoreIsRefused() {
        var quote = new PayoutFxService.Quote(new BigDecimal("1371.25"), "BOK_ECOS", LocalDate.parse("2026-10-31"));

        var atLimit = conversions.convert(13, quote);

        assertThat(atLimit.providerAmountMinor()).isEqualTo(1);
        assertThat(atLimit.fxRoundingExpenseWon()).isEqualTo(1);
        assertThatThrownBy(() -> conversions.convert(12, quote)).isInstanceOf(IllegalArgumentException.class);
    }

    /** 환산이 딱 떨어지면 반올림 비용은 0원이고, 0은 지급 거절 사유가 아니다. */
    @Test
    void exactConversionHasZeroRoundingExpense() {
        var quote = new PayoutFxService.Quote(new BigDecimal("1500"), "BOK_ECOS", LocalDate.parse("2026-10-31"));

        var result = conversions.convert(1_500, quote);

        assertThat(result.providerAmountMinor()).isEqualTo(100);
        assertThat(result.providerDebitBookValueWon()).isEqualTo(1_500);
        assertThat(result.fxRoundingExpenseWon()).isZero();
    }

    /** 환산 입력의 경계: 0은 0원으로 환산하고, 음수·null·0 이하 환율은 거절한다(0 환율이 0원으로 새지 않는다). */
    @Test
    void conversionHelpersAcceptZeroAmountsButRefuseNegativeNullAndNonPositiveRates() {
        BigDecimal rate = new BigDecimal("1371.25");

        assertThat(conversions.usdCentsToWonCeiling(0, rate)).isZero();
        assertThat(conversions.usdAmountToWonCeiling(BigDecimal.ZERO, rate)).isZero();
        assertThatThrownBy(() -> conversions.usdCentsToWonCeiling(-1, rate)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> conversions.usdCentsToWonCeiling(100, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> conversions.usdCentsToWonCeiling(100, BigDecimal.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> conversions.usdCentsToWonCeiling(100, new BigDecimal("-1")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> conversions.usdAmountToWonCeiling(new BigDecimal("-0.01"), rate))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> conversions.usdAmountToWonCeiling(null, rate)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> conversions.usdAmountToWonCeiling(BigDecimal.ONE, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> conversions.usdAmountToWonCeiling(BigDecimal.ONE, BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> conversions.usdAmountToWonCeiling(BigDecimal.ONE, new BigDecimal("-1")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

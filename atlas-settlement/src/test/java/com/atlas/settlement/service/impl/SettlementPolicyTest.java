package com.atlas.settlement.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** 수수료·보류 분해의 경계와 반올림 규칙을 고정한다. */
class SettlementPolicyTest {
    @Test
    void splitsGrossIntoFeeReserveAndSellerWithFloorRounding() {
        SettlementPolicy policy = new SettlementPolicy(1000, 1000); // 각 10%

        SettlementPolicy.Split split = policy.split(10_000);

        assertThat(split.feeAmountWon()).isEqualTo(1_000);
        assertThat(split.reserveAmountWon()).isEqualTo(1_000);
        assertThat(split.sellerAmountWon()).isEqualTo(8_000);
    }

    @Test
    void floorRoundingNeverInflatesSellerBeyondGross() {
        SettlementPolicy policy = new SettlementPolicy(333, 333);

        // 1,001 * 333 / 10000 = 33.33 -> floor 33 (반올림이면 34)
        SettlementPolicy.Split split = policy.split(1_001);

        assertThat(split.feeAmountWon()).isEqualTo(33);
        assertThat(split.reserveAmountWon()).isEqualTo(33);
        assertThat(split.feeAmountWon() + split.reserveAmountWon() + split.sellerAmountWon())
                .isEqualTo(1_001);
    }

    @Test
    void zeroRatesKeepEntireAmountWithSeller() {
        SettlementPolicy.Split split = new SettlementPolicy(0, 0).split(5_000);

        assertThat(split.feeAmountWon()).isZero();
        assertThat(split.reserveAmountWon()).isZero();
        assertThat(split.sellerAmountWon()).isEqualTo(5_000);
    }

    /** 요율 경계: 각 요율 0과 10,000 bps, 합계 10,000 bps는 받고 한 칸 바깥은 거절한다. */
    @Test
    void acceptsEveryRateBoundaryAndRejectsOneBeyond() {
        for (int[] invalid : new int[][] {{-1, 0}, {10_001, 0}, {0, -1}, {0, 10_001}, {5_000, 5_001}, {10_000, 1}}) {
            assertThatThrownBy(() -> new SettlementPolicy(invalid[0], invalid[1]))
                    .as("fee=%d reserve=%d", invalid[0], invalid[1])
                    .isInstanceOf(IllegalArgumentException.class);
        }
        SettlementPolicy allFee = new SettlementPolicy(10_000, 0);
        SettlementPolicy allReserve = new SettlementPolicy(0, 10_000);
        SettlementPolicy halves = new SettlementPolicy(5_000, 5_000);
        assertThat(allFee.feeRateBps()).isEqualTo(10_000);
        assertThat(allReserve.reserveRateBps()).isEqualTo(10_000);
        assertThat(halves.split(1_000).sellerAmountWon()).isZero();
    }

    /** 수수료 100%여도 판매자 몫 0원은 정상 분해다(음수만 거절). 합은 항상 gross다. */
    @Test
    void sellerShareMayBeExactlyZeroButTheSplitAlwaysSumsToGross() {
        SettlementPolicy.Split split = new SettlementPolicy(10_000, 0).split(1);

        assertThat(split.feeAmountWon()).isEqualTo(1);
        assertThat(split.sellerAmountWon()).isZero();
        assertThat(split.feeAmountWon() + split.reserveAmountWon() + split.sellerAmountWon())
                .isEqualTo(split.grossAmountWon());
    }

    /** 분해 결과는 직접 만들어도 합이 gross와 다르면 만들어지지 않는다(journal 분개 불변식). */
    @Test
    void splitRecordRefusesAnyBreakdownThatDoesNotSumToGross() {
        assertThatThrownBy(() -> new SettlementPolicy.Split(100, 10, 10, 81, 1000, 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SettlementPolicy.Split(100, 10, 10, 79, 1000, 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SettlementPolicy.Split(0, 0, 0, 0, 0, 0))
                .isInstanceOf(RuntimeException.class);
        assertThat(new SettlementPolicy.Split(100, 10, 10, 80, 1000, 1000).sellerAmountWon()).isEqualTo(80);
    }

    @Test
    void rejectsNonPositiveGross() {
        SettlementPolicy policy = new SettlementPolicy(100, 100);
        assertThatThrownBy(() -> policy.split(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.split(-1)).isInstanceOf(IllegalArgumentException.class);
    }
}

package com.atlas.ad.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class MoneyTest {
    @Test
    void parsesCpmWonToMicroWonAndCostsOneImpression() {
        long cpm = Money.parseCpmMicros("1000");
        assertThat(cpm).isEqualTo(1_000_000_000L);
        assertThat(Money.impressionCostMicros(cpm)).isEqualTo(1_000_000L);
        assertThat(Money.parseCpmMicros("12.345678")).isEqualTo(12_345_678L);
    }

    @Test
    void rejectsNegativeOrOverPreciseCpm() {
        assertThatThrownBy(() -> Money.parseCpmMicros("-1")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Money.parseCpmMicros("1.1234567")).isInstanceOf(IllegalArgumentException.class);
    }
}

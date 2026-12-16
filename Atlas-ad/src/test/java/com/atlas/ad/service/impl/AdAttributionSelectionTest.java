package com.atlas.ad.service.impl;

import static com.atlas.ad.service.impl.AdServingServiceImpl.selectAttribution;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.ad.config.AdProperties;
import com.atlas.ad.service.impl.AdServingServiceImpl.ConversionAttribution;
import com.atlas.ad.service.impl.AdServingServiceImpl.ConversionTarget;
import com.atlas.ad.service.impl.AdServingServiceImpl.MatchedItem;
import com.atlas.order.dto.response.OrderViewResponse.PaidAttribution;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AdAttributionSelectionTest {
    private static final Instant CLICK = Instant.parse("2026-12-01T00:00:00Z");
    private static final Instant END = CLICK.plusMillis(604_800_000L);
    private static final UUID SELLER = UUID.randomUUID();
    private static final UUID PRODUCT = UUID.randomUUID();
    private static final UUID A = UUID.fromString("7fffffff-0000-0000-0000-000000000000");
    private static final UUID B = UUID.fromString("80000000-0000-0000-0000-000000000000");
    private static final ConversionTarget TARGET = new ConversionTarget("token", SELLER.toString(),
            PRODUCT.toString(), "landing");

    @Test
    void firstEligibleOrderByTextualUuidWinsTiesInEitherInputOrder() {
        PaidAttribution a1 = row(A, CLICK, 20_000);
        PaidAttribution a2 = new PaidAttribution(A, UUID.randomUUID(), SELLER, UUID.randomUUID(),
                "landing", 5_000, "token", CLICK);
        PaidAttribution b = row(B, CLICK, 7_000);
        assertThat(A.compareTo(B)).isPositive();
        for (var rows : List.of(List.of(b, a2, a1), List.of(a1, a2, b))) {
            ConversionAttribution winner = selectAttribution(TARGET, rows, CLICK, END, END).orElseThrow();
            assertThat(winner.orderId()).isEqualTo(A);
            assertThat(winner.paidAt()).isEqualTo(CLICK);
            assertThat(winner.valueMicros()).isEqualTo(25_000_000_000L);
            assertThat(winner.items()).containsExactlyInAnyOrder(
                    new MatchedItem(a1.orderItemId(), 20_000_000_000L),
                    new MatchedItem(a2.orderItemId(), 5_000_000_000L));
        }
        assertThat(selectAttribution(TARGET, List.of(row(A, CLICK.plusSeconds(1), 1), b),
                CLICK, END, END).orElseThrow().orderId()).isEqualTo(B);
    }

    @Test
    void clickAndWindowEndAreInclusiveButFutureAndUnrelatedPurchasesAreNotEligible() {
        List<PaidAttribution> ignored = List.of(row(A, CLICK.minusNanos(1_000), 1),
                row(A, END.plusNanos(1_000), 1), row(A, null, 1),
                new PaidAttribution(A, UUID.randomUUID(), UUID.randomUUID(), PRODUCT,
                        "landing", 1, "token", CLICK),
                new PaidAttribution(A, UUID.randomUUID(), SELLER, PRODUCT, "landing", 1, null, CLICK),
                new PaidAttribution(A, UUID.randomUUID(), SELLER, PRODUCT, "landing", 1, "other", CLICK),
                new PaidAttribution(A, UUID.randomUUID(), SELLER, UUID.randomUUID(), "other", 1, "token", CLICK));
        assertThat(selectAttribution(TARGET, ignored, CLICK, END, END.plusSeconds(1))).isEmpty();
        PaidAttribution atEnd = row(A, END, 1);
        assertThat(selectAttribution(TARGET, List.of(atEnd), CLICK, END, END.minusNanos(1_000))).isEmpty();
        assertThat(selectAttribution(TARGET, List.of(atEnd), CLICK, END, END.plusSeconds(1))).isPresent();
        assertThat(selectAttribution(TARGET, List.of(row(A, CLICK, 1)), CLICK, END, CLICK)).isPresent();
    }

    @Test
    void invalidSelectedOrderIsNeverPartiallySavedOrReplacedByASecondOrder() {
        PaidAttribution original = row(A, CLICK, 1);
        PaidAttribution changed = new PaidAttribution(A, original.orderItemId(), SELLER, PRODUCT,
                "other", 2, "token", CLICK);
        for (var rows : List.of(List.of(original, original), List.of(original, changed),
                List.of(row(A, CLICK, 0), row(B, END, 1)), List.of(row(A, CLICK, -1)),
                List.of(original, row(A, END, 1)))) {
            assertThatThrownBy(() -> selectAttribution(TARGET, rows, CLICK, END, END))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (var rows : List.of(List.of(row(A, CLICK, Long.MAX_VALUE)),
                List.of(row(A, CLICK, Long.MAX_VALUE / 1_000_000), original))) {
            assertThatThrownBy(() -> selectAttribution(TARGET, rows, CLICK, END, END))
                    .isInstanceOf(ArithmeticException.class);
        }
    }

    @Test
    void modeMustBeExplicitExceptForAbsentLegacyDefault() {
        assertThat(new AdProperties(0, 0, 0, 0, 0, 0, 0, null).attributionMode()).isEqualTo("legacy");
        assertThatThrownBy(() -> new AdProperties(0, 0, 0, 0, 0, 0, 0, "singl-order"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static PaidAttribution row(UUID order, Instant at, long amount) {
        return new PaidAttribution(order, UUID.randomUUID(), SELLER, PRODUCT, "other", amount, "token", at);
    }
}

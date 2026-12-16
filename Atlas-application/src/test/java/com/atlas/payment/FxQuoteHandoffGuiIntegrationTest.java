package com.atlas.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.payment.FxHandoffFixture.Reply;
import com.atlas.payment.exception.PaymentException;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** 환율 인계 재현 중 실제 앱이 내보낸 시계열을 수집하는 진단 시험. */
@EnabledIfEnvironmentVariable(named = "FX_HANDOFF", matches = "1")
class FxQuoteHandoffGuiIntegrationTest extends PayPalIntegrationTestSupport {
    @Test
    @EnabledIfEnvironmentVariable(named = "FX_GUI", matches = "1")
    void exportsObservedQuoteAgeDecisionsAndBlockedSnapshots() throws Exception {
        requireBuyerApproval();
        try (var run = new FxHandoffFixture(true)) {
            run.start();
            var first = run.node(1);
            var second = run.node(2);
            UUID fixed = first.order();
            UUID pending = second.order();
            run.exposeScrapeTargets();

            run.scenario("GUI-fresh");
            Thread.sleep(3_000);
            run.reply(Reply.Q0);
            first.orders().submitPayment(fixed);
            assertThat(cents(run, fixed)).isEqualTo(1_291L);
            Thread.sleep(2_000);

            run.scenario("GUI-stale");
            run.reply(Reply.DOWN);
            var fetched = run.seed(596, 8);
            assertThat(second.cache().latestUsdKrwRate().wonPerUsd()).isEqualByComparingTo(new BigDecimal("1332.4"));
            assertThat(run.dbNow()).isBefore(fetched.plusSeconds(600));
            Thread.sleep(4_500);

            run.scenario("GUI-expired");
            assertThat(run.dbNow()).isAfter(fetched.plusSeconds(600)).isBefore(fetched.plusSeconds(604));
            var calls = providerCalls();
            assertThatThrownBy(() -> second.orders().submitPayment(pending))
                    .isInstanceOfSatisfying(PaymentException.class, failure ->
                            assertThat(failure.code()).isEqualTo(PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE));
            assertThat(cents(run, pending)).isNull();
            assertThat(providerCalls()).isEqualTo(calls);
            Thread.sleep(5_000);

            run.scenario("GUI-recovered");
            run.reply(Reply.Q1);
            second.orders().submitPayment(pending);
            assertThat(cents(run, pending)).isEqualTo(1_284L);
            assertThat(cents(run, fixed)).isEqualTo(1_291L);
            Thread.sleep(4_000);
        }
    }

    private static Long cents(FxHandoffFixture run, UUID orderId) {
        return run.admin.queryForObject("""
                SELECT provider_amount_minor FROM payment_attempt
                WHERE order_id = ?
                """, Long.class, orderId);
    }
}

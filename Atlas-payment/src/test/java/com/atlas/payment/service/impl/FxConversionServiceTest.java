package com.atlas.payment.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.payment.dto.response.FxResponse;
import com.atlas.payment.service.FxQuoteObserver;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.provider.exchange.BokEcosExchangeRateProvider;
import com.atlas.payment.provider.exchange.CachingExchangeRateProvider;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.function.Supplier;
import org.junit.jupiter.api.Nested;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FxConversionServiceTest {
    @Test
    void convertsKrwToUsdCentsUsingHalfUpAndReturnsTheRateSnapshot() {
        FxResponse.ExchangeRateQuote quote = new FxResponse.ExchangeRateQuote(
                new BigDecimal("1332.4"), "BOK_ECOS_731Y001_0000001", LocalDate.of(2026, 11, 13));
        FxConversionService service = service(() -> quote);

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

    /** 0 이하 원화나 0 이하 환율은 거절되고, 잘못된 원화 입력은 환율 조회(외부 호출)까지 가지 않는다. */
    @Test
    void refusesNonPositiveAmountsAndRatesAndNeverFetchesAQuoteForABadAmount() {
        AtomicInteger quoteRequests = new AtomicInteger();
        FxConversionService service = service(() -> {
            quoteRequests.incrementAndGet();
            return new FxResponse.ExchangeRateQuote(new BigDecimal("1332.4"), "BOK_ECOS_731Y001_0000001",
                    LocalDate.of(2026, 11, 13));
        });

        for (long badAmount : new long[] {0, -1}) {
            assertThatThrownBy(() -> service.convertKrwToUsdCents(badAmount))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("positive KRW");
            assertThatThrownBy(() -> FxConversionService.krwToUsdCents(badAmount, new BigDecimal("1332.4")))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("required");
        }
        for (BigDecimal badRate : new BigDecimal[] {null, BigDecimal.ZERO, new BigDecimal("-1332.4")}) {
            assertThatThrownBy(() -> FxConversionService.krwToUsdCents(1_000, badRate))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("required");
        }
        assertThat(quoteRequests).hasValue(0);
    }

    /** 상위가 누적 환불 원화를 capture보다 크게 넘겨도 환불 센트는 capture 남은 센트를 넘지 못한다. */
    @Test
    void refundCentsNeverExceedTheRemainingCaptureEvenWhenUpstreamOverstatesCumulativeWon() {
        BigDecimal rate = new BigDecimal("1500");

        // capture 1,500원 = 100센트, 이미 40센트 환불. 누적 3,000원(= 200센트)을 요구해도 남은 60센트까지만.
        long cents = FxConversionService.refundCents(3_000, 1_500, 100, 40, rate);

        assertThat(cents).isEqualTo(60);
    }

    @Nested
    class FxConversionServiceProviderUnavailableTest {

        private static final FxResponse.ExchangeRateQuote QUOTE = new FxResponse.ExchangeRateQuote(
                new BigDecimal("1332.4"), "BOK_ECOS_731Y001_0000001", LocalDate.of(2026, 11, 20));
        private static final Instant NOW = Instant.parse("2026-11-20T00:00:00Z");

        @Test
        void providerReturningNoQuoteSurfacesAsProviderUnavailableInsteadOfNullPointer() {
            // provider 가 계약을 어기고 null 을 돌려줘도 NPE 로 새지 않아야 한다.
            FxConversionService service = service(() -> null);

            assertProviderUnavailable(service);
        }

        @Test
        void coldCacheWithFailingUpstreamSurfacesAsProviderUnavailable() {
            // 재시작 직후 캐시가 비어 있고 ECOS 도 응답하지 않는 상황이다.
            FxConversionService service = service(() -> {
                throw new PaymentException(PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE, "ECOS down");
            }, new MutableClock(NOW));

            assertProviderUnavailable(service);
        }

        @Test
        void coldCacheWithEmptyUpstreamAnswerSurfacesAsProviderUnavailableAndRecoversOnRetry() {
            FxResponse.ExchangeRateQuote[] upstream = {null};
            FxConversionService service = service(() -> upstream[0], new MutableClock(NOW));

            assertProviderUnavailable(service);

            // 빈 응답을 캐시하지 않으므로 upstream 이 회복되면 같은 요청을 재시도해 바로 환산된다.
            upstream[0] = QUOTE;
            FxResponse.FxConversion conversion = service.convertKrwToUsdCents(1_000);
            assertThat(conversion.quote()).isEqualTo(QUOTE);
            assertThat(conversion.usdCents()).isEqualTo(75);
        }

        @Test
        void emptyUpstreamAnswerAfterTtlServesLastGoodQuoteWithinMaxStale() {
            FxResponse.ExchangeRateQuote[] upstream = {QUOTE};
            MutableClock clock = new MutableClock(NOW);
            FxConversionService service = service(() -> upstream[0], clock);
            service.convertKrwToUsdCents(1_000);

            upstream[0] = null;
            clock.advance(Duration.ofSeconds(61));

            // 빈 응답은 조회 실패와 같게 취급되어 허용 범위 안의 직전 고시값을 쓴다.
            FxResponse.FxConversion conversion = service.convertKrwToUsdCents(1_000);
            assertThat(conversion.quote()).isEqualTo(QUOTE);
            assertThat(conversion.usdCents()).isEqualTo(75);

            // 허용 범위를 넘으면 낡은 환율 대신 일시 장애로 알린다.
            clock.advance(Duration.ofMinutes(10));
            assertProviderUnavailable(service);
        }

        @Test
        void freshQuoteStillConverts() {
            FxConversionService service = service(() -> QUOTE, new MutableClock(NOW));

            FxResponse.FxConversion conversion = service.convertKrwToUsdCents(1_000);

            assertThat(conversion.quote()).isEqualTo(QUOTE);
            assertThat(conversion.usdCents()).isEqualTo(75);
        }

        private static void assertProviderUnavailable(FxConversionService service) {
            assertThatThrownBy(() -> service.convertKrwToUsdCents(1_000))
                    .isInstanceOfSatisfying(PaymentException.class, exception -> assertThat(exception.code())
                            .isEqualTo(PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE));
        }
    }

    @Test
    void laterSuccessDoesNotRenewAnEarlierConversionProofOrRepriceAnExistingRefund() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-15T00:00:00Z"));
        AtomicInteger serial = new AtomicInteger();
        FxConversionService service = service(() -> new FxResponse.ExchangeRateQuote(
                new BigDecimal(serial.incrementAndGet() == 1 ? "1332.4" : "1340"),
                "BOK_ECOS_731Y001_0000001", LocalDate.of(2026, 12, 15)), clock);
        var old = service.prepareKrwToUsdCents(17_200);
        assertThat(old.conversion().usdCents()).isEqualTo(1_291);
        clock.advance(Duration.ofSeconds(600));
        var current = service.prepareKrwToUsdCents(17_200);
        assertThat(current.conversion().usdCents()).isEqualTo(1_284);
        old.requireValid();
        clock.advance(Duration.ofNanos(1));
        assertThatThrownBy(old::requireValid).isInstanceOf(PaymentException.class);
        current.requireValid();
        BigDecimal bookedRate = old.conversion().quote().wonPerUsd();
        long partial = FxConversionService.refundCents(8_600, 17_200, 1_291, 0, bookedRate);
        long rest = FxConversionService.refundCents(17_200, 17_200, 1_291, partial, bookedRate);
        assertThat(partial + rest).isEqualTo(1_291);
        assertThat(serial).hasValue(2);
    }

    private static FxConversionService service(Supplier<FxResponse.ExchangeRateQuote> supplier) {
        return service(supplier, Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
    }

    private static FxConversionService service(Supplier<FxResponse.ExchangeRateQuote> supplier, Clock clock) {
        return new FxConversionService(caching(supplier, clock), FxQuoteObserver.NONE);
    }

    private static CachingExchangeRateProvider caching(Supplier<FxResponse.ExchangeRateQuote> upstream, Clock clock) {
        BokEcosExchangeRateProvider delegate = mock(BokEcosExchangeRateProvider.class);
        when(delegate.latestUsdKrwRate()).thenAnswer(invocation -> upstream.get());
        Instant start = clock.instant();
        return new CachingExchangeRateProvider(delegate, () -> Duration.between(start, clock.instant()).toNanos(),
                Duration.ofSeconds(60), Duration.ofMinutes(10), Duration.ofSeconds(15), null, FxQuoteObserver.NONE);
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant current) {
            this.current = current;
        }

        void advance(Duration amount) {
            current = current.plus(amount);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}

package com.atlas.payment.provider.exchange;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.payment.dto.response.FxResponse;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.persistence.projection.SharedExchangeRateQuote;
import com.atlas.payment.repository.ExchangeRateQuoteRepository;
import com.atlas.payment.service.FxQuoteObserver;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class CachingExchangeRateProviderTest {
    private static final FxResponse.ExchangeRateQuote QUOTE = new FxResponse.ExchangeRateQuote(
            new BigDecimal("1332.4"), "BOK_ECOS_731Y001_0000001", LocalDate.of(2026, 11, 20));

    @Test
    void repeatedLookupsWithinTtlHitTheDelegateOnce() {
        AtomicInteger calls = new AtomicInteger();
        // 결제가 반복되어도 같은 고시값을 재사용해야 외부 호출이 늘지 않는다.
        CachingExchangeRateProvider provider =
                provider(calls, () -> QUOTE, Instant.parse("2026-11-20T00:00:00Z"));

        for (int index = 0; index < 3; index++) {
            assertThat(provider.latestUsdKrwRate()).isEqualTo(QUOTE);
        }

        assertThat(calls).hasValue(1);
    }

    @Test
    void ttlExpiryTriggersExactlyOneRefresh() {
        AtomicInteger calls = new AtomicInteger();
        MutableClock clock = new MutableClock(Instant.parse("2026-11-20T00:00:00Z"));
        CachingExchangeRateProvider provider = cache(
                delegate(calls, () -> QUOTE), clock, Duration.ofSeconds(60), Duration.ofMinutes(10));

        provider.latestUsdKrwRate();
        clock.advance(Duration.ofSeconds(61));
        provider.latestUsdKrwRate();
        provider.latestUsdKrwRate();

        assertThat(calls).hasValue(2);
    }

    @Test
    void concurrentColdStartCollapsesToASingleExternalCall() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        // 첫 호출을 붙잡아 나머지 스레드가 동시에 캐시 미스에 도달하게 만든다.
        CachingExchangeRateProvider provider = provider(calls, () -> {
            entered.countDown();
            try {
                if (!release.await(3, TimeUnit.SECONDS)) throw new AssertionError("Timed out releasing delegate");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            return QUOTE;
        }, Instant.parse("2026-11-20T00:00:00Z"));

        int threads = 8;
        try (var executor = Executors.newFixedThreadPool(threads)) {
            List<Future<FxResponse.ExchangeRateQuote>> futures = new ArrayList<>();
            for (int index = 0; index < threads; index++) {
                futures.add(executor.submit(provider::latestUsdKrwRate));
            }
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            for (Future<FxResponse.ExchangeRateQuote> future : futures) {
                assertThat(future.get(5, TimeUnit.SECONDS)).isEqualTo(QUOTE);
            }
        }

        // thundering herd 방지: 8개 동시 요청이 외부 호출 1회로 접힌다.
        assertThat(calls).hasValue(1);
    }

    @Test
    void failureServesTheLastGoodQuoteWhileWithinMaxStale() {
        AtomicInteger calls = new AtomicInteger();
        MutableClock clock = new MutableClock(Instant.parse("2026-11-20T00:00:00Z"));
        boolean[] healthy = {true};
        CachingExchangeRateProvider provider = cache(
                delegate(calls, () -> {
                    if (!healthy[0]) {
                        throw new PaymentException(PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE,
                                "provider down");
                    }
                    return QUOTE;
                }), clock, Duration.ofSeconds(60), Duration.ofMinutes(10));

        provider.latestUsdKrwRate();
        healthy[0] = false;
        clock.advance(Duration.ofSeconds(90));

        // 외부가 죽어도 허용 staleness 안이면 결제를 계속할 수 있어야 한다.
        assertThat(provider.latestUsdKrwRate()).isEqualTo(QUOTE);
    }

    @Test
    void failureBeyondMaxStaleFailsInsteadOfSilentlyUsingOldRates() {
        AtomicInteger calls = new AtomicInteger();
        MutableClock clock = new MutableClock(Instant.parse("2026-11-20T00:00:00Z"));
        boolean[] healthy = {true};
        CachingExchangeRateProvider provider = cache(
                delegate(calls, () -> {
                    if (!healthy[0]) {
                        throw new PaymentException(PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE,
                                "provider down");
                    }
                    return QUOTE;
                }), clock, Duration.ofSeconds(60), Duration.ofMinutes(10));

        provider.latestUsdKrwRate();
        healthy[0] = false;
        clock.advance(Duration.ofMinutes(11));

        // 허용 범위를 넘은 낡은 환율로 조용히 결제하지 않는다.
        assertThatThrownBy(provider::latestUsdKrwRate).isInstanceOf(PaymentException.class);
    }

    @Test
    void failureBackoffStopsRepeatedProviderCallsWhileServingTheStaleQuote() {
        AtomicInteger calls = new AtomicInteger();
        MutableClock clock = new MutableClock(Instant.parse("2026-11-20T00:00:00Z"));
        boolean[] healthy = {true};
        CachingExchangeRateProvider provider = cache(
                delegate(calls, () -> {
                    if (!healthy[0]) {
                        throw new PaymentException(PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE,
                                "provider down");
                    }
                    return QUOTE;
                }), clock, Duration.ofSeconds(60), Duration.ofMinutes(10), Duration.ofSeconds(15));
        provider.latestUsdKrwRate();
        healthy[0] = false;
        clock.advance(Duration.ofSeconds(90));

        // 첫 실패 뒤 backoff(최대 18초) 안에서는 요청이 몇 번이든 외부를 다시 부르지 않고 낡은 값을 바로 받는다.
        for (int index = 0; index < 5; index++) {
            assertThat(provider.latestUsdKrwRate()).isEqualTo(QUOTE);
            clock.advance(Duration.ofMillis(500));
        }

        assertThat(calls).hasValue(2);
    }

    @Test
    void providerIsCalledAgainOnceTheBackoffHasPassedAndRecoveryRefreshesTheQuote() {
        AtomicInteger calls = new AtomicInteger();
        MutableClock clock = new MutableClock(Instant.parse("2026-11-20T00:00:00Z"));
        boolean[] healthy = {true};
        FxResponse.ExchangeRateQuote recovered = new FxResponse.ExchangeRateQuote(
                new BigDecimal("1340.0"), "BOK_ECOS_731Y001_0000002", LocalDate.of(2026, 11, 21));
        CachingExchangeRateProvider provider = cache(
                delegate(calls, () -> {
                    if (!healthy[0]) {
                        throw new PaymentException(PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE,
                                "provider down");
                    }
                    return calls.get() == 1 ? QUOTE : recovered;
                }), clock, Duration.ofSeconds(60), Duration.ofMinutes(10), Duration.ofSeconds(15));
        provider.latestUsdKrwRate();
        healthy[0] = false;
        clock.advance(Duration.ofSeconds(90));
        provider.latestUsdKrwRate();

        healthy[0] = true;
        clock.advance(Duration.ofSeconds(20));

        assertThat(provider.latestUsdKrwRate()).isEqualTo(recovered);
        assertThat(calls).hasValue(3);
    }

    @Test
    void freshSharedQuoteIsUsedWithoutCallingDelegateAcrossReplicas() {
        AtomicInteger calls = new AtomicInteger();
        Instant dbNow = Instant.parse("2026-11-20T00:00:30Z");
        ExchangeRateQuoteRepository quotes = mock(ExchangeRateQuoteRepository.class);
        when(quotes.find()).thenReturn(Optional.of(new SharedExchangeRateQuote(QUOTE.wonPerUsd(), QUOTE.source(), QUOTE.asOfDate(), dbNow.minusSeconds(30), null, dbNow)));
        CachingExchangeRateProvider provider = cache(
                delegate(calls, () -> QUOTE), Clock.fixed(dbNow, ZoneOffset.UTC),
                Duration.ofSeconds(60), Duration.ofMinutes(10), Duration.ofSeconds(15), quotes);

        assertThat(provider.latestUsdKrwRate()).isEqualTo(QUOTE);
        assertThat(calls).hasValue(0);
    }

    @Test
    void refreshedQuoteAndFailureBackoffArePersistedToSharedCache() {
        AtomicInteger calls = new AtomicInteger();
        MutableClock clock = new MutableClock(Instant.parse("2026-11-20T00:00:00Z"));
        boolean[] healthy = {true};
        ExchangeRateQuoteRepository quotes = mock(ExchangeRateQuoteRepository.class);
        Instant initial = clock.instant();
        when(quotes.find()).thenAnswer(ignored -> clock.instant().equals(initial) ? Optional.empty()
                : Optional.of(new SharedExchangeRateQuote(QUOTE.wonPerUsd(), QUOTE.source(),
                        QUOTE.asOfDate(), initial, null, clock.instant())));
        when(quotes.databaseNow()).thenReturn(initial);
        when(quotes.saveSuccess(any(), any(), any(), any(), isNull())).thenReturn(1);
        when(quotes.saveFailure(any(), eq(initial))).thenReturn(1);
        CachingExchangeRateProvider provider = cache(
                delegate(calls, () -> {
                    if (!healthy[0]) throw new PaymentException(PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE,
                            "provider down");
                    return QUOTE;
                }), clock, Duration.ofSeconds(60), Duration.ofMinutes(10), Duration.ofSeconds(15), quotes);
        provider.latestUsdKrwRate();
        verify(quotes).saveSuccess(QUOTE.wonPerUsd(), QUOTE.source(), QUOTE.asOfDate(), initial, null);
        healthy[0] = false;
        clock.advance(Duration.ofSeconds(90));
        provider.latestUsdKrwRate();
        verify(quotes).saveFailure(any(Duration.class), eq(initial));
    }

    private static final Instant SUCCESS = Instant.parse("2026-12-15T00:00:00Z");

    @Test
    void handingOffDuringBackoffDoesNotRenewTheLastGoodQuote() {
        MutableClock clock = new MutableClock(SUCCESS.plusSeconds(599));
        ExchangeRateQuoteRepository quotes = sharedAt(clock, SUCCESS.plusMillis(600_500));
        AtomicInteger calls = new AtomicInteger();
        CachingExchangeRateProvider provider = cache(
                delegate(calls, () -> null), clock, Duration.ofSeconds(60), Duration.ofMinutes(10),
                Duration.ofSeconds(15), quotes);

        assertThat(provider.latestUsdKrwRate()).isEqualTo(QUOTE);
        clock.advance(Duration.ofSeconds(1));
        assertThat(provider.latestUsdKrwRate()).isEqualTo(QUOTE);
        assertThat(calls).hasValue(0);
        clock.advance(Duration.ofNanos(1));

        assertUnavailable(provider);
        clock.advance(Duration.ofSeconds(1).minusNanos(1));
        assertUnavailable(provider);
        assertThat(calls).hasValue(2);
    }

    @Test
    void expiredWhileWaitingForTheDelegateIsNotAValidFallback() {
        MutableClock clock = new MutableClock(SUCCESS.plusSeconds(599));
        ExchangeRateQuoteRepository quotes = sharedAt(clock, null);
        CachingExchangeRateProvider provider = cache(() -> {
            clock.advance(Duration.ofSeconds(2));
            throw new PaymentException(PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE, "ECOS unavailable");
        }, clock, Duration.ofSeconds(60), Duration.ofMinutes(10), Duration.ofSeconds(15), quotes);

        assertUnavailable(provider);
    }

    private static ExchangeRateQuoteRepository sharedAt(Clock clock, Instant retry) {
        ExchangeRateQuoteRepository quotes = mock(ExchangeRateQuoteRepository.class);
        when(quotes.find()).thenAnswer(ignored -> Optional.of(new SharedExchangeRateQuote(QUOTE.wonPerUsd(),
                QUOTE.source(), QUOTE.asOfDate(), SUCCESS, retry, clock.instant())));
        return quotes;
    }

    private static void assertUnavailable(CachingExchangeRateProvider provider) {
        assertThatThrownBy(provider::latestUsdKrwRate)
                .isInstanceOfSatisfying(PaymentException.class, failure ->
                        assertThat(failure.code()).isEqualTo(PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE));
    }

    private static final FxResponse.ExchangeRateQuote NEXT = new FxResponse.ExchangeRateQuote(
            new BigDecimal("1340"), QUOTE.source(), QUOTE.asOfDate());
    private static final Duration TTL = Duration.ofSeconds(60);
    private static final Duration LIMIT = Duration.ofSeconds(600);

    @Test
    void refreshesAtTtlAndRequiresAnotherRealSuccessEvenForTheSameRate() {
        AtomicLong tick = new AtomicLong();
        AtomicInteger calls = new AtomicInteger();
        var provider = timed(tick, () -> calls.incrementAndGet() == 2 ? NEXT : QUOTE, null);
        assertThat(provider.latestUsdKrwRate()).isEqualTo(QUOTE);
        tick.set(TTL.toNanos() - 1);
        assertThat(provider.latestUsdKrwRate()).isEqualTo(QUOTE);
        tick.incrementAndGet();
        assertThat(provider.latestUsdKrwRate()).isEqualTo(NEXT);
        tick.addAndGet(TTL.toNanos());
        var first = provider.latestWithValidity();
        tick.addAndGet(TTL.toNanos());
        var second = provider.latestWithValidity();
        assertThat(first.quote()).isEqualTo(second.quote());
        tick.addAndGet(LIMIT.minus(TTL).toNanos() + 1);
        assertThatThrownBy(first::requireValid).isInstanceOf(PaymentException.class);
        second.requireValid();
        assertThat(calls).hasValue(4);
    }

    @Test
    void includesReadAndWriteDelaysAndKeepsUsablePositiveControl() {
        for (long age : new long[] {590, 599}) {
            AtomicLong tick = new AtomicLong();
            var quotes = mock(ExchangeRateQuoteRepository.class);
            when(quotes.find()).thenAnswer(ignored -> {
                tick.addAndGet(Duration.ofMillis(750).toNanos());
                return row(QUOTE, SUCCESS, SUCCESS.plusSeconds(age), null);
            });
            when(quotes.saveFailure(any(), eq(SUCCESS))).thenAnswer(ignored -> {
                tick.addAndGet(Duration.ofMillis(750).toNanos());
                return 1;
            });
            var provider = timed(tick, () -> null, quotes);

            if (age == 590) assertThat(provider.latestUsdKrwRate()).isEqualTo(QUOTE);
            else assertUnavailable(provider);
        }
    }

    @Test
    void retryWindowExpiresDuringTransportAndDoesNotRenewOnHandoff() {
        AtomicLong tick = new AtomicLong();
        var quotes = mock(ExchangeRateQuoteRepository.class);
        when(quotes.find()).thenAnswer(ignored -> {
            tick.addAndGet(Duration.ofSeconds(2).toNanos());
            return row(QUOTE, SUCCESS, SUCCESS.plusSeconds(100), SUCCESS.plusSeconds(101));
        });
        when(quotes.databaseNow()).thenReturn(SUCCESS.plusSeconds(102));
        when(quotes.saveSuccess(any(), any(), any(), any(), eq(SUCCESS))).thenReturn(1);
        var provider = timed(tick, () -> NEXT, quotes);

        assertThat(provider.latestUsdKrwRate()).isEqualTo(NEXT);
        assertThat(provider.latestUsdKrwRate()).isEqualTo(NEXT);
        verify(quotes, times(1)).find();
    }

    @Test
    void bindsSuccessBeforeTheWriteWaitAndRoundsTowardThePast() {
        AtomicLong tick = new AtomicLong();
        var quotes = mock(ExchangeRateQuoteRepository.class);
        when(quotes.databaseNow()).thenAnswer(ignored -> {
            tick.set(1_001L);
            return SUCCESS.plusSeconds(10);
        });
        Instant bound = SUCCESS.plusSeconds(10).minusNanos(2_000);
        when(quotes.saveSuccess(any(), any(), any(), eq(bound), isNull())).thenAnswer(ignored -> {
            tick.set(LIMIT.toNanos() + 1);
            return 1;
        });
        var provider = timed(tick, () -> QUOTE, quotes);

        assertUnavailable(provider);
        verify(quotes).saveSuccess(QUOTE.wonPerUsd(), QUOTE.source(), QUOTE.asOfDate(), bound, null);
        verify(quotes, never()).saveFailure(any(), any());
    }

    @Test
    void delayedSuccessOrFailureRereadsTheWinnerOnceAndDoesNotBackOffItsGeneration() {
        for (boolean success : List.of(false, true)) {
            AtomicLong tick = new AtomicLong();
            var quotes = mock(ExchangeRateQuoteRepository.class);
            when(quotes.find()).thenReturn(row(QUOTE, SUCCESS, SUCCESS.plusSeconds(599), null))
                    .thenReturn(row(NEXT, SUCCESS.plusSeconds(600), SUCCESS.plusSeconds(601), null));
            when(quotes.databaseNow()).thenReturn(SUCCESS.plusSeconds(599));
            var provider = timed(tick, () -> success ? QUOTE : null, quotes);

            assertThat(provider.latestUsdKrwRate()).isEqualTo(NEXT);
            assertThat(provider.latestUsdKrwRate()).isEqualTo(NEXT);
            verify(quotes, times(2)).find();
            if (success) verify(quotes, never()).saveFailure(any(), any());
            else verify(quotes).saveFailure(any(), eq(SUCCESS));
        }
    }

    @Test
    void failedWriteCannotTurnAValidatedQuoteIntoAFailedRefresh() {
        AtomicLong tick = new AtomicLong();
        var quotes = mock(ExchangeRateQuoteRepository.class);
        when(quotes.find()).thenReturn(row(QUOTE, SUCCESS, SUCCESS.plusSeconds(601), null));
        when(quotes.databaseNow()).thenReturn(SUCCESS.plusSeconds(601));
        when(quotes.saveSuccess(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("ack lost"));
        var provider = timed(tick, () -> NEXT, quotes);

        assertThat(provider.latestUsdKrwRate()).isEqualTo(NEXT);
        verify(quotes, never()).saveFailure(any(), any());
    }

    @Test
    void missingSharedReadDoesNotAllowBlindWritesOrHideTheUpstreamOutage() {
        var quotes = mock(ExchangeRateQuoteRepository.class);
        when(quotes.find()).thenThrow(new IllegalStateException("read denied"));
        var tick = new AtomicLong();
        var provider = timed(tick, () -> tick.get() == 0 ? NEXT : null, quotes);
        assertThat(provider.latestUsdKrwRate()).isEqualTo(NEXT);
        tick.set(LIMIT.toNanos());
        assertThat(provider.latestUsdKrwRate()).isEqualTo(NEXT);
        tick.incrementAndGet();
        assertUnavailable(provider);
        verify(quotes, never()).databaseNow();
        verify(quotes, never()).saveSuccess(any(), any(), any(), any(), any());
        verify(quotes, never()).saveFailure(any(), any());
    }

    @Test
    void futureFetchAndBackwardTicksAreNeverZeroAge() {
        var quotes = mock(ExchangeRateQuoteRepository.class);
        when(quotes.find()).thenReturn(row(QUOTE, SUCCESS.plusNanos(1_000), SUCCESS, null));
        AtomicLong tick = new AtomicLong();
        assertUnavailable(timed(tick, () -> null, quotes));
        var provider = timed(tick, () -> tick.get() == 0 ? NEXT : null, null);
        var proof = provider.latestWithValidity();
        tick.set(-1);
        assertThatThrownBy(proof::requireValid).isInstanceOf(PaymentException.class);
        assertUnavailable(provider);
    }

    @Test
    void anOlderDbClockCannotReduceAnAlreadyObservedAgeOrPoisonTheNextSuccess() {
        var quotes = mock(ExchangeRateQuoteRepository.class);
        when(quotes.find()).thenReturn(row(QUOTE, SUCCESS, SUCCESS.plusSeconds(599), SUCCESS.plusSeconds(600)))
                .thenReturn(row(QUOTE, SUCCESS, SUCCESS.plusSeconds(300), SUCCESS.plusSeconds(700)));
        AtomicLong tick = new AtomicLong();
        var provider = timed(tick, () -> null, quotes);
        assertThat(provider.latestUsdKrwRate()).isEqualTo(QUOTE);
        tick.set(Duration.ofSeconds(2).toNanos());
        assertUnavailable(provider);
        verify(quotes, never()).saveFailure(any(), any());
    }

    @Test
    void observerFailureDoesNotChangeTheDecision() {
        AtomicLong tick = new AtomicLong();
        FxQuoteObserver broken = new FxQuoteObserver() {
            @Override
            public void decision(Route route, Decision result, Duration age) {
                throw new IllegalStateException("observer down");
            }

            @Override
            public void waitTime(Wait stage, Duration elapsed) {
                throw new IllegalStateException("observer down");
            }
        };
        var provider = new CachingExchangeRateProvider(() -> tick.get() == 0 ? QUOTE : null, tick::get, TTL, LIMIT,
                Duration.ZERO, null, broken);
        assertThat(provider.latestUsdKrwRate()).isEqualTo(QUOTE);
        tick.set(LIMIT.toNanos() + 1);
        assertUnavailable(provider);
    }

    @Test
    void eightReadersKeepTheirGenerationAndDeadlineAcrossOneThousandRefreshes() throws Exception {
        final int readers = 8;
        final int changes = 1_000;
        AtomicLong tick = new AtomicLong();
        AtomicInteger calls = new AtomicInteger();
        var provider = timed(tick, () -> calls.getAndIncrement() % 2 == 0 ? QUOTE : NEXT, null);
        provider.latestUsdKrwRate();
        CyclicBarrier barrier = new CyclicBarrier(readers + 1);
        try (var executor = Executors.newFixedThreadPool(readers + 1)) {
            List<Future<Integer>> results = new ArrayList<>();
            for (int reader = 0; reader < readers; reader++) {
                results.add(executor.submit(() -> {
                    int checked = 0;
                    for (int index = 0; index < changes; index++) {
                        var before = provider.latestWithValidity();
                        barrier.await(5, TimeUnit.SECONDS);
                        barrier.await(5, TimeUnit.SECONDS);
                        var after = provider.latestWithValidity();
                        assertThat(before.quote()).isEqualTo(index % 2 == 0 ? QUOTE : NEXT);
                        assertThat(after.quote()).isEqualTo(index % 2 == 0 ? NEXT : QUOTE);
                        assertThatThrownBy(before::requireValid).isInstanceOf(PaymentException.class);
                        after.requireValid();
                        checked++;
                    }
                    return checked;
                }));
            }
            for (int index = 0; index < changes; index++) {
                barrier.await(5, TimeUnit.SECONDS);
                tick.addAndGet(LIMIT.toNanos() + 1);
                provider.latestUsdKrwRate();
                barrier.await(5, TimeUnit.SECONDS);
            }
            for (var result : results) assertThat(result.get(5, TimeUnit.SECONDS)).isEqualTo(changes);
        }
        assertThat(calls).hasValue(changes + 1);
    }

    private static Optional<SharedExchangeRateQuote> row(FxResponse.ExchangeRateQuote quote, Instant fetched,
            Instant now, Instant retry) {
        return Optional.of(new SharedExchangeRateQuote(quote.wonPerUsd(), quote.source(), quote.asOfDate(),
                fetched, retry, now));
    }

    private static CachingExchangeRateProvider timed(AtomicLong tick, ExchangeRateProvider delegate,
            ExchangeRateQuoteRepository quotes) {
        return new CachingExchangeRateProvider(delegate, tick::get, TTL, LIMIT, Duration.ZERO, quotes,
                FxQuoteObserver.NONE);
    }

    @Test
    void rejectsMisconfiguredStalenessWindow() {
        AtomicInteger calls = new AtomicInteger();
        assertThatThrownBy(() -> cache(
                delegate(calls, () -> QUOTE), Clock.systemUTC(),
                Duration.ofMinutes(10), Duration.ofSeconds(60)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static CachingExchangeRateProvider cache(ExchangeRateProvider delegate, Clock clock, Duration ttl,
            Duration maxStale) {
        return cache(delegate, clock, ttl, maxStale, Duration.ofSeconds(15));
    }

    private static CachingExchangeRateProvider cache(ExchangeRateProvider delegate, Clock clock, Duration ttl,
            Duration maxStale, Duration retry) {
        return cache(delegate, clock, ttl, maxStale, retry, null);
    }

    private static CachingExchangeRateProvider cache(ExchangeRateProvider delegate, Clock clock, Duration ttl,
            Duration maxStale, Duration retry, ExchangeRateQuoteRepository quotes) {
        Instant start = clock.instant();
        return new CachingExchangeRateProvider(delegate, () -> Duration.between(start, clock.instant()).toNanos(),
                ttl, maxStale, retry, quotes, FxQuoteObserver.NONE);
    }

    private static CachingExchangeRateProvider provider(AtomicInteger calls,
            Supplier<FxResponse.ExchangeRateQuote> supplier, Instant now) {
        return cache(delegate(calls, supplier),
                Clock.fixed(now, ZoneOffset.UTC), Duration.ofSeconds(60), Duration.ofMinutes(10));
    }

    private static ExchangeRateProvider delegate(AtomicInteger calls,
            Supplier<FxResponse.ExchangeRateQuote> supplier) {
        ExchangeRateProvider delegate = mock(ExchangeRateProvider.class);
        when(delegate.latestUsdKrwRate()).thenAnswer(invocation -> {
            calls.incrementAndGet();
            return supplier.get();
        });
        return delegate;
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant start) {
            this.current = start;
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

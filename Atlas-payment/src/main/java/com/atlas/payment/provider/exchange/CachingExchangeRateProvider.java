package com.atlas.payment.provider.exchange;

import static com.atlas.payment.service.FxQuoteObserver.observe;

import com.atlas.payment.dto.response.FxResponse;
import com.atlas.payment.exception.PaymentException;
import com.atlas.payment.persistence.projection.SharedExchangeRateQuote;
import com.atlas.payment.repository.ExchangeRateQuoteRepository;
import com.atlas.payment.service.FxQuoteObserver;
import com.atlas.payment.service.FxQuoteObserver.Decision;
import com.atlas.payment.service.FxQuoteObserver.Route;
import com.atlas.payment.service.FxQuoteObserver.Wait;
import com.atlas.payment.service.FxQuoteObserver.Write;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * 같은 프로세스 안에서는 한 요청만 외부 환율을 갱신한다. 성공 시각은 재시도나 노드 인계로 바뀌지 않는다.
 * 정상 적중은 메모리만 읽는다. 기한을 넘긴 값은 재시도 대기 중이라도 외부 조회 없이 돌려주지 않는다.
 */
@Component
@Primary
public class CachingExchangeRateProvider implements ExchangeRateProvider {
    private static final Logger LOGGER = LoggerFactory.getLogger(CachingExchangeRateProvider.class);
    private static final double BACKOFF_JITTER = 0.2;

    private final ExchangeRateProvider delegate;
    private final ExchangeRateQuoteRepository sharedQuotes;
    private final LongSupplier ticks;
    private final Duration ttl;
    private final Duration maxStale;
    private final Duration failureBackoff;
    private final FxQuoteObserver observer;
    private final ReentrantLock refreshLock = new ReentrantLock();

    // 나이·재시도와 환율을 따로 읽으면 갱신 중에 서로 다른 세대가 섞인다.
    private volatile Entry cached;
    private Instant lastDbTime; // refreshLock 안에서만 접근

    @Autowired
    public CachingExchangeRateProvider(
            @Qualifier("exchangeRateProviderDelegate") ExchangeRateProvider delegate,
            @Value("${atlas.payment.fx.cache-ttl:PT60S}") Duration ttl,
            @Value("${atlas.payment.fx.max-stale:PT10M}") Duration maxStale,
            @Value("${atlas.payment.fx.failure-backoff:PT15S}") Duration failureBackoff,
            ObjectProvider<ExchangeRateQuoteRepository> sharedQuotes,
            @Value("${atlas.payment.fx.shared-mode:verified}") String mode,
            ObjectProvider<FxQuoteObserver> observer) {
        this(delegate, System::nanoTime, ttl, maxStale, failureBackoff,
                switch (mode) {
                    case "verified" -> sharedQuotes.getIfAvailable();
                    case "local-only" -> null;
                    default -> throw new IllegalArgumentException("fx shared-mode must be verified or local-only");
                }, observer.getIfAvailable(() -> FxQuoteObserver.NONE));
    }

    public CachingExchangeRateProvider(ExchangeRateProvider delegate, LongSupplier ticks, Duration ttl,
            Duration maxStale, Duration failureBackoff, ExchangeRateQuoteRepository sharedQuotes,
            FxQuoteObserver observer) {
        this.delegate = Objects.requireNonNull(delegate);
        this.sharedQuotes = sharedQuotes;
        this.ticks = Objects.requireNonNull(ticks);
        this.ttl = Objects.requireNonNull(ttl);
        this.maxStale = Objects.requireNonNull(maxStale);
        this.failureBackoff = Objects.requireNonNull(failureBackoff);
        this.observer = Objects.requireNonNull(observer);
        if (failureBackoff.isNegative()) throw new IllegalArgumentException("fx failure backoff must not be negative");
        if (ttl.isNegative() || ttl.isZero()) throw new IllegalArgumentException("fx cache ttl must be positive");
        if (maxStale.compareTo(ttl) < 0) {
            throw new IllegalArgumentException("fx max-stale must be at least the cache ttl");
        }
    }

    @Override
    public FxResponse.ExchangeRateQuote latestUsdKrwRate() {
        return latestWithValidity().quote();
    }

    public TimedQuote latestWithValidity() {
        Entry local = cached;
        if (reusable(local)) return issue(local, Route.LOCAL);
        long start = ticks.getAsLong();
        refreshLock.lock();
        try {
            recordWait(Wait.REFRESH_LOCK, start);
            local = cached;
            if (reusable(local)) return issue(local, Route.LOCAL);
            Observation observed = readShared(local);
            Entry shared = observed.entry();
            if (reusable(shared)) {
                cached = shared;
                return issue(shared, Route.SHARED);
            }
            return refresh(local, observed);
        } finally {
            refreshLock.unlock();
        }
    }

    private TimedQuote refresh(Entry local, Observation observed) {
        long start = ticks.getAsLong();
        FxResponse.ExchangeRateQuote quote;
        try {
            quote = delegate.latestUsdKrwRate();
        } catch (RuntimeException failure) {
            LOGGER.warn("Exchange-rate refresh failed: {}", failure.getClass().getSimpleName());
            quote = null;
        }
        long received = ticks.getAsLong();
        recordWait(Wait.DELEGATE, start);
        if (received - start < 0) {
            cached = null;
            return issue(null, Route.REFRESH);
        }
        if (quote != null) {
            Entry refreshed = new Entry(quote, Duration.ZERO, received, null, Duration.ZERO);
            cached = observed.writable() ? saveSuccess(refreshed, observed) : refreshed;
        } else {
            Duration backoff = jittered(failureBackoff);
            Entry fallback = younger(local, observed.entry(), received);
            cached = saveFailure(observed, fallback, local, received, backoff);
        }
        return issue(cached, Route.REFRESH);
    }

    private Observation readShared(Entry local) {
        if (sharedQuotes == null) return Observation.DISABLED;
        long start = ticks.getAsLong();
        try {
            SharedExchangeRateQuote row = sharedQuotes.find().orElse(null);
            if (row == null) return new Observation(null, true);
            Instant fetched = row.fetchedAt();
            Instant now = row.dbNow();
            if (!acceptDbTime(now) || fetched.isAfter(now)) return Observation.DISABLED;
            Duration age = Duration.between(fetched, now);
            if (local != null && local.generation() != null) {
                if (fetched.isBefore(local.generation())) return Observation.DISABLED;
                if (fetched.equals(local.generation())) {
                    Duration previous = local.age(start);
                    if (previous == null) return Observation.DISABLED;
                    if (age.compareTo(previous) < 0) age = previous;
                }
            }
            // SQL 직전부터 경과를 더한다. DB에서 값을 읽기 전의 대기를 중복 계산해도 기한을 늦추지는 않는다.
            Duration retry = row.retryNotBefore() == null ? Duration.ZERO : Duration.between(now, row.retryNotBefore());
            var quote = new FxResponse.ExchangeRateQuote(row.wonPerUsd(), row.source(), row.asOfDate());
            return new Observation(new Entry(quote, age, start, fetched, retry), true);
        } catch (RuntimeException failure) {
            LOGGER.warn("Shared exchange-rate read failed: {}", failure.getClass().getSimpleName());
            return Observation.DISABLED;
        } finally {
            recordWait(Wait.DB, start);
        }
    }

    private boolean acceptDbTime(Instant now) {
        if (lastDbTime != null && now.isBefore(lastDbTime)) return false;
        lastDbTime = now;
        return true;
    }

    private Entry saveSuccess(Entry refreshed, Observation observed) {
        long start = ticks.getAsLong();
        Instant fetched;
        int changes;
        try {
            Instant dbNow = sharedQuotes.databaseNow();
            Duration elapsed = refreshed.age(ticks.getAsLong());
            if (elapsed == null || !acceptDbTime(dbNow)) {
                observe(() -> observer.sharedWrite(Write.ERROR));
                return refreshed;
            }
            // DB 응답까지의 경과를 빼고 마이크로초 미만은 버린다. UPDATE가 지연돼도 성공 시각은 그대로다.
            fetched = dbNow.minus(elapsed).truncatedTo(ChronoUnit.MICROS);
            var quote = refreshed.quote();
            changes = sharedQuotes.saveSuccess(quote.wonPerUsd(), quote.source(), quote.asOfDate(), fetched,
                    observed.entry() == null ? null : observed.entry().generation());
        } catch (RuntimeException failure) {
            writeError(failure);
            return refreshed;
        } finally {
            recordWait(Wait.DB, start);
        }
        if (changes == 0) return winnerOr(refreshed);
        observe(() -> observer.sharedWrite(Write.APPLIED));
        return new Entry(refreshed.quote(), Duration.ZERO, refreshed.anchor(), fetched, Duration.ZERO);
    }

    private Entry saveFailure(Observation observed, Entry fallback, Entry local, long received, Duration backoff) {
        if (observed.entry() != null) {
            int changes;
            long start = ticks.getAsLong();
            try {
                changes = sharedQuotes.saveFailure(backoff, observed.entry().generation());
            } catch (RuntimeException failure) {
                writeError(failure);
                return withRetry(fallback, received, backoff);
            } finally {
                recordWait(Wait.DB, start);
            }
            if (changes == 0) return winnerOr(local);
            observe(() -> observer.sharedWrite(Write.APPLIED));
        }
        return withRetry(fallback, received, backoff);
    }

    private void writeError(RuntimeException failure) {
        observe(() -> observer.sharedWrite(Write.ERROR));
        LOGGER.warn("Shared exchange-rate write failed: {}", failure.getClass().getSimpleName());
    }

    private Entry winnerOr(Entry local) {
        observe(() -> observer.sharedWrite(Write.LOST));
        Entry winner = readShared(local).entry();
        if (winner == null) return local;
        if (winner.generation().equals(local == null ? null : local.generation())) return winner;
        return allowed(age(winner, ticks.getAsLong())) ? winner : local;
    }

    private static Entry withRetry(Entry entry, long received, Duration backoff) {
        Duration age = age(entry, received);
        return age == null ? null : new Entry(entry.quote(), age, received, entry.generation(), backoff);
    }

    private static Entry younger(Entry local, Entry shared, long now) {
        Duration localAge = age(local, now);
        Duration sharedAge = age(shared, now);
        if (localAge == null) return shared;
        if (shared != null && shared.generation().equals(local.generation())) return shared;
        return sharedAge == null || localAge.compareTo(sharedAge) <= 0 ? local : shared;
    }

    private boolean reusable(Entry entry) {
        if (entry == null) return false;
        long now = ticks.getAsLong();
        Duration age = entry.age(now);
        return allowed(age) && (age.compareTo(ttl) < 0
                || Duration.ofNanos(now - entry.anchor()).compareTo(entry.retry()) < 0);
    }

    private boolean allowed(Duration age) {
        return age != null && age.compareTo(maxStale) <= 0;
    }

    private TimedQuote issue(Entry entry, Route route) {
        Duration age = age(entry, ticks.getAsLong());
        Decision result = age == null ? Decision.UNPROVEN : !allowed(age) ? Decision.EXPIRED
                : age.compareTo(ttl) < 0 ? Decision.FRESH : Decision.STALE;
        observe(() -> observer.decision(route, result, age));
        if (!allowed(age)) throw unavailable();
        TimedQuote timed = new TimedQuote(entry);
        timed.requireValid();
        return timed;
    }

    private static Duration age(Entry entry, long now) {
        return entry == null ? null : entry.age(now);
    }

    private void recordWait(Wait stage, long start) {
        long elapsed = ticks.getAsLong() - start;
        if (elapsed >= 0) observe(() -> observer.waitTime(stage, Duration.ofNanos(elapsed)));
    }

    private static PaymentException unavailable() {
        return new PaymentException(PaymentException.Code.PAYMENT_PROVIDER_UNAVAILABLE,
                "Exchange-rate quote is unavailable or expired");
    }

    private static Duration jittered(Duration base) {
        double factor = 1.0 + (ThreadLocalRandom.current().nextDouble() * 2 - 1) * BACKOFF_JITTER;
        return Duration.ofMillis(Math.round(base.toMillis() * factor));
    }

    private record Observation(Entry entry, boolean writable) {
        private static final Observation DISABLED = new Observation(null, false);
    }

    private record Entry(FxResponse.ExchangeRateQuote quote, Duration initialAge, long anchor,
            Instant generation, Duration retry) {
        Duration age(long now) {
            long elapsed = now - anchor;
            if (elapsed < 0) return null;
            try {
                return initialAge.plusNanos(elapsed);
            } catch (ArithmeticException overflow) {
                return null;
            }
        }
    }

    /** 결제 고정까지 같은 세대를 붙든다. 이후 다른 요청의 성공으로 이 증명의 기한이 늘지 않는다. */
    public final class TimedQuote {
        private final Entry entry;

        private TimedQuote(Entry entry) {
            this.entry = entry;
        }

        public FxResponse.ExchangeRateQuote quote() {
            return entry.quote();
        }

        public void requireValid() {
            if (!allowed(entry.age(ticks.getAsLong()))) throw unavailable();
        }
    }

    /** 테스트 초기화 전용. 운영에서는 공유 행을 지우지 않는다. */
    public void clear() {
        refreshLock.lock();
        try {
            cached = null;
            lastDbTime = null;
            if (sharedQuotes != null) sharedQuotes.clear();
        } finally {
            refreshLock.unlock();
        }
    }
}

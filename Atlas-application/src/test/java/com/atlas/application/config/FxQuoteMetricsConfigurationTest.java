package com.atlas.application.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.payment.service.FxQuoteObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class FxQuoteMetricsConfigurationTest {
    @Test
    void distinguishesBlockedFromReusedAndDoesNotCountUnknownAgeAsZero() {
        var registry = new SimpleMeterRegistry();
        try {
            var observer = new FxQuoteMetricsConfiguration().fxQuoteObserver(registry);
            observer.decision(FxQuoteObserver.Route.SHARED, FxQuoteObserver.Decision.STALE, Duration.ofSeconds(599));
            observer.decision(FxQuoteObserver.Route.REFRESH, FxQuoteObserver.Decision.UNPROVEN, null);
            observer.sharedWrite(FxQuoteObserver.Write.ERROR);
            observer.waitTime(FxQuoteObserver.Wait.ATTEMPT_LOCK, Duration.ofMillis(70));
            observer.snapshot(FxQuoteObserver.Snapshot.BLOCKED);
            observer.snapshot(FxQuoteObserver.Snapshot.REUSED);

            assertThat(registry.get("atlas.payment.fx.age").timer().count()).isEqualTo(1);
            assertThat(registry.get("atlas.payment.fx.age").timer().totalTime(TimeUnit.SECONDS)).isEqualTo(599);
            assertThat(registry.get("atlas.payment.fx.decisions").tags("route", "shared", "result", "stale")
                    .counter().count()).isOne();
            assertThat(registry.get("atlas.payment.fx.wait").tag("stage", "attempt_lock").timer()
                    .totalTime(TimeUnit.MILLISECONDS)).isEqualTo(70);
            assertThat(registry.get("atlas.payment.fx.shared.write").tag("result", "error").counter().count()).isOne();
            assertThat(registry.get("atlas.payment.fx.snapshot").tag("result", "blocked").counter().count()).isOne();
            assertThat(registry.get("atlas.payment.fx.snapshot").tag("result", "fixed").counter().count()).isZero();
        } finally {
            registry.close();
        }
    }
}

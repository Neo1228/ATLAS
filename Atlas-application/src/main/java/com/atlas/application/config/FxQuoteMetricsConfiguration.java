package com.atlas.application.config;

import com.atlas.payment.service.FxQuoteObserver;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Locale;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 정상 적중에서는 계측기 등록·태그 조합 없이 미리 만든 계측기만 갱신한다. */
@Configuration(proxyBeanMethods = false)
public class FxQuoteMetricsConfiguration {
    @Bean
    FxQuoteObserver fxQuoteObserver(MeterRegistry registry) {
        return new Metrics(registry);
    }

    private static final class Metrics implements FxQuoteObserver {
        private final EnumMap<Route, EnumMap<Decision, Counter>> decisions = new EnumMap<>(Route.class);
        private final EnumMap<Write, Counter> writes = new EnumMap<>(Write.class);
        private final EnumMap<Wait, Timer> waits = new EnumMap<>(Wait.class);
        private final EnumMap<Snapshot, Counter> snapshots = new EnumMap<>(Snapshot.class);
        private final Timer age;

        Metrics(MeterRegistry registry) {
            age = registry.timer("atlas.payment.fx.age");
            for (Route route : Route.values()) {
                var outcomes = new EnumMap<Decision, Counter>(Decision.class);
                for (Decision result : Decision.values()) {
                    outcomes.put(result, registry.counter("atlas.payment.fx.decisions",
                            "route", tag(route), "result", tag(result)));
                }
                decisions.put(route, outcomes);
            }
            for (Write result : Write.values()) {
                writes.put(result, registry.counter("atlas.payment.fx.shared.write", "result", tag(result)));
            }
            for (Wait stage : Wait.values()) {
                waits.put(stage, registry.timer("atlas.payment.fx.wait", "stage", tag(stage)));
            }
            for (Snapshot result : Snapshot.values()) {
                snapshots.put(result, registry.counter("atlas.payment.fx.snapshot", "result", tag(result)));
            }
        }

        private static String tag(Enum<?> value) {
            return value.name().toLowerCase(Locale.ROOT);
        }

        @Override
        public void decision(Route route, Decision result, Duration elapsed) {
            decisions.get(route).get(result).increment();
            if (elapsed != null) age.record(elapsed);
        }

        @Override
        public void sharedWrite(Write result) {
            writes.get(result).increment();
        }

        @Override
        public void waitTime(Wait stage, Duration elapsed) {
            waits.get(stage).record(elapsed);
        }

        @Override
        public void snapshot(Snapshot result) {
            snapshots.get(result).increment();
        }
    }
}

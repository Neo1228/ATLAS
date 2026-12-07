package com.atlas.ai.service;

import java.time.Duration;

/** 공급자별 cooldown circuit breaker 설정. disabled이면 기존 동작과 같다. */
public record LlmCircuitSettings(boolean enabled, int failureThreshold, Duration cooldown) {
    public LlmCircuitSettings {
        if (failureThreshold < 1) throw new IllegalArgumentException("failureThreshold must be positive");
        if (cooldown == null || cooldown.isNegative() || cooldown.isZero()) {
            throw new IllegalArgumentException("cooldown must be positive");
        }
    }

    public static LlmCircuitSettings disabled() {
        return new LlmCircuitSettings(false, 1, Duration.ofSeconds(1));
    }
}

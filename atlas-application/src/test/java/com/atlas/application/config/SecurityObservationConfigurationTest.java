package com.atlas.application.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.security.config.observation.SecurityObservationSettings;

class SecurityObservationConfigurationTest {

    @Test
    void disablesFilterChainRequestObservationsButKeepsAuthenticationAndAuthorization() {
        SecurityObservationSettings settings = new SecurityObservationConfiguration().securityObservationSettings();

        assertThat(settings.shouldObserveRequests()).isFalse();
        assertThat(settings.shouldObserveAuthentications()).isTrue();
        assertThat(settings.shouldObserveAuthorizations()).isTrue();
    }
}

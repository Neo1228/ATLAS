package com.atlas.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.atlas.ad.service.AdServingService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

class AdConversionSchedulerTest {
    @Test
    void failedReconciliationIncrementsFailureCounter() {
        AdServingService serving = mock(AdServingService.class);
        when(serving.reconcileConversions()).thenThrow(new IllegalStateException("down"));
        SimpleMeterRegistry meters = new SimpleMeterRegistry();

        new AdConversionScheduler(serving, meters).reconcile();

        assertThat(meters.counter("atlas.ad.conversion.reconcile.failed").count()).isEqualTo(1.0);
    }
}

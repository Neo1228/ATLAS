package com.atlas.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.atlas.application.persistence.projection.AdmissionFairnessSnapshot;
import com.atlas.application.repository.AdmissionFairnessMetricsRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

class AdmissionFairnessMetricsWorkerTest {
    private final AdmissionFairnessMetricsRepository repository = mock(AdmissionFairnessMetricsRepository.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AdmissionFairnessMetricsWorker worker =
            new AdmissionFairnessMetricsWorker(repository, meters);

    @Test
    void publishesWorstJainRepeatShareAndExpiredWaiterRatioWithoutIdentityTags() {
        when(repository.snapshot()).thenReturn(new AdmissionFairnessSnapshot(0.82, 0.25, 0.05));

        worker.refresh();

        assertThat(meters.get("atlas.admission.fairness.jain").gauge().value()).isEqualTo(0.82);
        assertThat(meters.get("atlas.admission.fairness.repeat_share").gauge().value()).isEqualTo(0.25);
        assertThat(meters.get("atlas.admission.fairness.waiter_expired_ratio").gauge().value()).isEqualTo(0.05);
        assertThat(meters.get("atlas.admission.fairness.jain").gauge().getId().getTags()).isEmpty();
    }

    @Test
    void keepsTheLastSnapshotWhenTheScanFails() {
        when(repository.snapshot()).thenReturn(new AdmissionFairnessSnapshot(0.82, 0.25, 0.05));
        worker.refresh();
        when(repository.snapshot()).thenThrow(new DataAccessResourceFailureException("database unavailable"));

        worker.refresh();

        assertThat(meters.get("atlas.admission.fairness.jain").gauge().value()).isEqualTo(0.82);
    }
}

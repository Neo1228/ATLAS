package com.atlas.payment.service.impl;

import com.atlas.payment.repository.PayPalReconciliationCheckpointRepository;
import com.atlas.payment.service.PayPalReconciliationCheckpointService;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class PayPalReconciliationCheckpointServiceImpl implements PayPalReconciliationCheckpointService {
    private final PayPalReconciliationCheckpointRepository repository;

    public PayPalReconciliationCheckpointServiceImpl(PayPalReconciliationCheckpointRepository repository) {
        this.repository = Objects.requireNonNull(repository);
    }

    @Override
    public boolean claim(String jobKey, UUID leaseToken) {
        return repository.claim(jobKey, leaseToken);
    }

    @Override
    public boolean renew(String jobKey, UUID leaseToken) {
        return repository.renew(jobKey, leaseToken);
    }

    @Override
    public Optional<Instant> lastSuccessfulAt(String jobKey) {
        return repository.lastSuccessfulAt(jobKey);
    }

    @Override
    public boolean advance(String jobKey, UUID leaseToken, Instant completedThrough) {
        return repository.advance(jobKey, leaseToken, completedThrough);
    }

    @Override
    public boolean complete(String jobKey, UUID leaseToken, Instant completedThrough) {
        return repository.complete(jobKey, leaseToken, completedThrough);
    }

    @Override
    public boolean release(String jobKey, UUID leaseToken) {
        return repository.release(jobKey, leaseToken);
    }
}

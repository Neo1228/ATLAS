package com.atlas.payment.service;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface PayPalReconciliationCheckpointService {
    boolean claim(String jobKey, UUID leaseToken);

    boolean renew(String jobKey, UUID leaseToken);

    Optional<Instant> lastSuccessfulAt(String jobKey);

    boolean advance(String jobKey, UUID leaseToken, Instant completedThrough);

    boolean complete(String jobKey, UUID leaseToken, Instant completedThrough);

    boolean release(String jobKey, UUID leaseToken);
}

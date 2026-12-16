package com.atlas.payment.service.impl;

import com.atlas.payment.repository.PaymentReconciliationRepository;
import com.atlas.payment.service.PaymentReconciliationQueryService;
import java.util.Collection;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PaymentReconciliationQueryServiceImpl implements PaymentReconciliationQueryService {
    private final PaymentReconciliationRepository repository;

    public PaymentReconciliationQueryServiceImpl(PaymentReconciliationRepository repository) {
        this.repository = Objects.requireNonNull(repository);
    }

    @Override
    @Transactional(readOnly = true)
    public Set<UUID> existingRefundOperationIds(Collection<UUID> refundOperationIds) {
        return repository.existingRefundOperationIds(refundOperationIds);
    }

    @Override
    @Transactional(readOnly = true)
    public Set<UUID> capturedAttemptIdsWithOrder() {
        return repository.capturedAttemptIdsWithOrder();
    }

    @Override
    @Transactional(readOnly = true)
    public Set<UUID> existingAttemptIds(Collection<UUID> attemptIds) {
        return repository.existingAttemptIds(attemptIds);
    }
}

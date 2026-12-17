package com.atlas.payment.service.impl;

import com.atlas.payment.dto.response.PaymentReconciliationResponse;
import com.atlas.payment.model.PaymentRefundResultStatus;
import com.atlas.payment.repository.PaymentReconciliationRepository;
import com.atlas.payment.service.PaymentReconciliationQueryService;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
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

    @Override
    @Transactional(readOnly = true)
    public List<PaymentReconciliationResponse.RefundResultDelivery> deliveredRefundResultDeliveries() {
        return repository.deliveredRefundResultOutboxRows().stream()
                .map(row -> new PaymentReconciliationResponse.RefundResultDelivery(row.refundOperationId(),
                        row.amountWon(), PaymentRefundResultStatus.valueOf(row.resultStatus())))
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<UUID> staleRefundResultOutboxIds(Instant createdBefore) {
        return repository.staleRefundResultOutboxIds(createdBefore);
    }
}

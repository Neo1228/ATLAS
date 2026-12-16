package com.atlas.payment.service.impl;

import com.atlas.payment.dto.response.PayPalReportMatchResponse;
import com.atlas.payment.dto.response.PayPalReportMatchSourceResponse;
import com.atlas.payment.repository.PayPalReportMatchSourceRepository;
import com.atlas.payment.service.PayPalReportMatchSourceQueryService;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PayPalReportMatchSourceQueryServiceImpl implements PayPalReportMatchSourceQueryService {
    private final PayPalReportMatchSourceRepository repository;

    public PayPalReportMatchSourceQueryServiceImpl(PayPalReportMatchSourceRepository repository) {
        this.repository = Objects.requireNonNull(repository);
    }

    @Override
    @Transactional(readOnly = true)
    public List<PayPalReportMatchSourceResponse.Fact> findByRecordIds(Collection<String> recordIds) {
        if (recordIds == null || recordIds.isEmpty()) return List.of();
        LinkedHashSet<String> ids = recordIds.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(id -> !id.isEmpty())
                .collect(LinkedHashSet::new, LinkedHashSet::add, LinkedHashSet::addAll);
        if (ids.isEmpty()) return List.of();
        return repository.findByRecordIds(ids).stream()
                .map(source -> new PayPalReportMatchSourceResponse.Fact(
                        source.recordId(), PayPalReportMatchResponse.Kind.valueOf(source.matchKind()),
                        source.confirmed(), source.captureId(), source.providerAmountMinor(),
                        source.providerCurrency(), source.ledgerSourceId(), source.refundOperationId()))
                .toList();
    }
}

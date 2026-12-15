package com.atlas.application.service.impl;

import com.atlas.application.persistence.projection.PayPalReportMatchFacts;
import com.atlas.application.repository.PayPalReportMatchRepository;
import com.atlas.payment.dto.response.PayPalReportMatchResponse;
import com.atlas.payment.service.PayPalReportMatchQueryService;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** payment·order table을 함께 읽는 report 대사 query. payment module은 interface만 노출한다. */
@Service
public class PayPalReportMatchQueryServiceImpl implements PayPalReportMatchQueryService {
    private final PayPalReportMatchRepository repository;

    public PayPalReportMatchQueryServiceImpl(PayPalReportMatchRepository repository) {
        this.repository = Objects.requireNonNull(repository);
    }

    @Override
    @Transactional(readOnly = true)
    public List<PayPalReportMatchResponse.Candidate> findByRecordIds(Collection<String> recordIds) {
        return repository.findByRecordIds(recordIds).stream()
                .map(PayPalReportMatchQueryServiceImpl::toCandidate)
                .toList();
    }

    private static PayPalReportMatchResponse.Candidate toCandidate(PayPalReportMatchFacts facts) {
        return new PayPalReportMatchResponse.Candidate(
                facts.recordId(), PayPalReportMatchResponse.Kind.valueOf(facts.matchKind()),
                facts.confirmed(), facts.captureId(), facts.providerAmountMinor(), facts.providerCurrency(),
                facts.ledgerSourceId());
    }
}

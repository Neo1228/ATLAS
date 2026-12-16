package com.atlas.application.service.impl;

import com.atlas.order.service.OrderRefundReconciliationQueryService;
import com.atlas.payment.dto.response.PayPalReportMatchResponse;
import com.atlas.payment.dto.response.PayPalReportMatchSourceResponse;
import com.atlas.payment.service.PayPalReportMatchQueryService;
import com.atlas.payment.service.PayPalReportMatchSourceQueryService;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** payment·order 소유 계약을 조합하는 report 대사 query. payment module은 interface만 노출한다. */
@Service
public class PayPalReportMatchQueryServiceImpl implements PayPalReportMatchQueryService {
    private final PayPalReportMatchSourceQueryService paymentSources;
    private final OrderRefundReconciliationQueryService orderRefunds;

    public PayPalReportMatchQueryServiceImpl(PayPalReportMatchSourceQueryService paymentSources,
            OrderRefundReconciliationQueryService orderRefunds) {
        this.paymentSources = Objects.requireNonNull(paymentSources);
        this.orderRefunds = Objects.requireNonNull(orderRefunds);
    }

    @Override
    @Transactional(readOnly = true)
    public List<PayPalReportMatchResponse.Candidate> findByRecordIds(Collection<String> recordIds) {
        List<PayPalReportMatchSourceResponse.Fact> facts = paymentSources.findByRecordIds(recordIds);
        if (facts.isEmpty()) return List.of();
        Set<UUID> refundOperationIds = facts.stream()
                .map(PayPalReportMatchSourceResponse.Fact::refundOperationId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<UUID, UUID> orderRefundIds = refundOperationIds.isEmpty()
                ? Map.of()
                : orderRefunds.refundIdsByPaymentOperationIds(refundOperationIds);
        return facts.stream()
                .map(fact -> toCandidate(fact, orderRefundIds))
                .toList();
    }

    private static PayPalReportMatchResponse.Candidate toCandidate(
            PayPalReportMatchSourceResponse.Fact fact, Map<UUID, UUID> orderRefundIds) {
        UUID ledgerSourceId = fact.refundOperationId() == null
                ? fact.ledgerSourceId()
                : orderRefundIds.getOrDefault(fact.refundOperationId(), fact.refundOperationId());
        return new PayPalReportMatchResponse.Candidate(
                fact.recordId(), fact.kind(), fact.confirmed(), fact.captureId(),
                fact.providerAmountMinor(), fact.providerCurrency(), ledgerSourceId);
    }
}

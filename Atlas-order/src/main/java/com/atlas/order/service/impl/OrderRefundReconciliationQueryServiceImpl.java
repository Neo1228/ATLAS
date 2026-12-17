package com.atlas.order.service.impl;

import com.atlas.order.dto.response.OrderRefundReconciliationResponse;
import com.atlas.order.model.OrderRefundPaymentStatus;
import com.atlas.order.repository.OrderRefundRepository;
import com.atlas.order.service.OrderRefundReconciliationQueryService;
import java.util.Collection;
import java.util.stream.Collectors;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderRefundReconciliationQueryServiceImpl implements OrderRefundReconciliationQueryService {
    private final OrderRefundRepository refunds;

    public OrderRefundReconciliationQueryServiceImpl(OrderRefundRepository refunds) {
        this.refunds = Objects.requireNonNull(refunds);
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, UUID> refundIdsByPaymentOperationIds(Collection<UUID> paymentOperationIds) {
        return refunds.refundIdsByPaymentOperationIds(paymentOperationIds);
    }

    @Override
    @Transactional(readOnly = true)
    public List<OrderRefundReconciliationResponse.CompletedPaymentRefund> completedPaymentRefunds() {
        return refunds.findCompletedPaymentRefunds().stream()
                .map(refund -> new OrderRefundReconciliationResponse.CompletedPaymentRefund(
                        refund.refundId(), refund.sellerId(), refund.amountWon(),
                        refund.paymentRefundOperationId()))
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, OrderRefundReconciliationResponse.PaymentRefundFact> paymentRefundFactsByOperationIds(
            Collection<UUID> paymentOperationIds) {
        return refunds.findPaymentRefundFactsByOperationIds(paymentOperationIds).stream()
                .collect(Collectors.toMap(row -> row.paymentOperationId(),
                        row -> new OrderRefundReconciliationResponse.PaymentRefundFact(row.refundId(),
                                row.amountWon(), OrderRefundPaymentStatus.valueOf(row.paymentStatus()))));
    }
}

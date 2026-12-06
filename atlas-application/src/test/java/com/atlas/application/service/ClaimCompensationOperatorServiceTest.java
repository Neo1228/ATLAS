package com.atlas.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.model.BuyerCheckoutState;
import com.atlas.order.service.CheckoutFinalizationService;
import com.atlas.order.service.CheckoutPaymentService;
import com.atlas.order.service.OrderRefundService;
import com.atlas.payment.dto.response.PaymentRefundResponse;
import com.atlas.payment.model.PaymentRefundState;
import com.atlas.payment.service.PaymentService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ClaimCompensationOperatorServiceTest {
    @Test
    void retryCountsStartedAndCompletedOperations() {
        UUID checkoutId = UUID.randomUUID();
        UUID operationId = UUID.randomUUID();
        CheckoutPaymentService checkouts = mock(CheckoutPaymentService.class);
        CheckoutFinalizationService finalizer = mock(CheckoutFinalizationService.class);
        OrderRefundService refunds = mock(OrderRefundService.class);
        PaymentService payments = mock(PaymentService.class);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        CheckoutResponse checkout = mock(CheckoutResponse.class);
        when(checkout.state()).thenReturn(BuyerCheckoutState.INVENTORY_CLAIM_PENDING);
        when(checkouts.find(checkoutId)).thenReturn(checkout);
        when(refunds.retryClaimRejectedRefunds(checkoutId, "operator-7")).thenReturn(List.of(operationId));
        when(payments.findRefundOperation(operationId)).thenReturn(new PaymentRefundResponse(operationId,
                UUID.randomUUID(), "capture", 100, "KRW", "refund", PaymentRefundState.COMPLETED, Instant.now()));
        ClaimCompensationOperatorService service = new ClaimCompensationOperatorService(
                checkouts, finalizer, refunds, payments, meters);

        CheckoutResponse response = service.retry(checkoutId, "operator-7");

        assertThat(response).isSameAs(checkout);
        verify(payments).retryRefundOperation(operationId);
        verify(refunds).reconcilePayPalRefund(operationId);
        assertThat(meters.get("atlas.order.inventory.claim_compensation.retry.requests")
                .tag("result", "started").counter().count()).isEqualTo(1);
        assertThat(meters.get("atlas.order.inventory.claim_compensation.retry.operations")
                .tag("result", "completed").counter().count()).isEqualTo(1);
    }
}

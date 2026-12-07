package com.atlas.order.dto.response;

import com.atlas.order.model.SubscriptionInvoiceStatus;
import com.atlas.order.model.SubscriptionPlanStatus;
import com.atlas.order.model.SubscriptionStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class SubscriptionResponse {
    private SubscriptionResponse() {
    }

    public record Plan(UUID planId, UUID sellerId, String skuId, String name, long amountWon,
            int billingIntervalDays, SubscriptionPlanStatus status) {
    }

    public record SubscriptionView(UUID subscriptionId, UUID planId, UUID sellerId, String skuId,
            String buyerRef, int quantity, long unitAmountWon, int billingIntervalDays,
            SubscriptionStatus status, Instant currentPeriodStart, Instant currentPeriodEnd,
            Instant nextBillingAt, int failedPaymentCount) {
    }

    public record Invoice(UUID invoiceId, UUID subscriptionId, Instant periodStart, Instant periodEnd,
            long amountWon, SubscriptionInvoiceStatus status, int attemptCount, Instant nextAttemptAt,
            String failureCode) {
    }

    public record InvoiceList(List<Invoice> items) {
    }
}

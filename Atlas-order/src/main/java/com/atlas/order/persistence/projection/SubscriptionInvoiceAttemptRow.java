package com.atlas.order.persistence.projection;

import com.atlas.order.model.SubscriptionInvoiceAction;
import com.atlas.order.model.SubscriptionInvoiceStatus;
import java.time.Instant;

/** 기간·금액은 청구서의 불변값이므로 재생에 필요한 변경값만 저장한다. */
public record SubscriptionInvoiceAttemptRow(
        SubscriptionInvoiceAction action, String requestFailureCode, SubscriptionInvoiceStatus statusAfter,
        int countAfter, Instant nextAttemptAfter, String failureCodeAfter) {
}

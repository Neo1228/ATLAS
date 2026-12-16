package com.atlas.order.service;

import com.atlas.order.dto.request.SubscriptionRequest;
import com.atlas.order.dto.response.SubscriptionResponse;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface SubscriptionService {
    SubscriptionResponse.Plan createPlan(UUID sellerId, SubscriptionRequest.CreatePlan request);

    List<SubscriptionResponse.Plan> listSellerPlans(UUID sellerId);

    SubscriptionResponse.Plan updatePlan(UUID sellerId, UUID planId, SubscriptionRequest.UpdatePlan request);

    SubscriptionResponse.Plan deactivatePlan(UUID sellerId, UUID planId);

    SubscriptionResponse.SubscriptionView subscribe(String buyerRef, SubscriptionRequest.Subscribe request);

    List<SubscriptionResponse.SubscriptionView> listBuyerSubscriptions(String buyerRef);

    SubscriptionResponse.SubscriptionView pause(String buyerRef, UUID subscriptionId);

    SubscriptionResponse.SubscriptionView resume(String buyerRef, UUID subscriptionId);

    SubscriptionResponse.SubscriptionView skipNext(String buyerRef, UUID subscriptionId);

    SubscriptionResponse.SubscriptionView skipNext(String buyerRef, UUID subscriptionId, Instant expectedPeriodStart);

    SubscriptionResponse.SubscriptionView cancel(String buyerRef, UUID subscriptionId);

    SubscriptionResponse.InvoiceList listInvoices(String buyerRef, UUID subscriptionId);

    /** due ACTIVE subscription의 기간 invoice를 만들고 다음 기간으로 전진한다. 반복 실행 멱등. */
    int generateDueInvoices(int limit);

    /** 결제 성공을 반영한다. provider 연동 전에는 운영·테스트 경로에서만 호출한다. */
    SubscriptionResponse.Invoice markInvoicePaid(UUID invoiceId);

    SubscriptionResponse.Invoice markInvoicePaid(UUID invoiceId, String idempotencyKey);

    /** 같은 청구서의 세 번째 실패로 FAILED 전환. 해지·정지 우선순위는 ADR-0205 참고. */
    SubscriptionResponse.Invoice recordInvoiceFailure(UUID invoiceId, String failureCode);

    SubscriptionResponse.Invoice recordInvoiceFailure(UUID invoiceId, String failureCode, String idempotencyKey);
}

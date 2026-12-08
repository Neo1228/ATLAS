package com.atlas.payment.service;

import com.atlas.payment.dto.response.WebhookRetryResponse;
import com.atlas.payment.dto.response.PaymentWebhookEventResponse;
import com.atlas.payment.model.WebhookRetryFailure;

/** 검증된 PayPal 웹훅의 재시도 대기열. 저장한 뒤 worker가 lease를 얻어 처리하고 결과를 기록한다. */
public interface PayPalWebhookRetryService {
    void enqueue(PaymentWebhookEventResponse event);

    WebhookRetryResponse.RetryPoll pollDue();

    WebhookRetryResponse.RetryPoll pollDue(int batchSize);

    boolean complete(String eventId, String leaseOwner);

    boolean reschedule(String eventId, int attempt, String leaseOwner, WebhookRetryFailure failure, String reason);

    boolean reject(String eventId, int attempt, String leaseOwner, String reason);

    boolean defer(String eventId, int attempt, String leaseOwner, String reason);

    Double oldestPendingAgeSeconds();
}

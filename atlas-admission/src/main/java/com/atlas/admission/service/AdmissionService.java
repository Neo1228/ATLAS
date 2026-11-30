package com.atlas.admission.service;

import com.atlas.admission.dto.response.AdmissionResponse;
import com.atlas.admission.dto.request.AdmissionRequest;
import com.atlas.admission.model.CheckoutSlotReleaseReason;

import java.time.Duration;
import java.util.UUID;

public interface AdmissionService {
    int expireDueTickets();

    /**
     * 종료된(EXPIRED·CHECKOUT_FAILED) ticket 중 retention보다 오래됐고 어떤 주문도 가리키지 않는 것을 최대 batchSize개 지운다.
     * 주문이 가리키는 ticket은 주문 조회가 계속 읽으므로 남긴다(ADR-0088).
     */
    int purgeTombstones(Duration retention, int batchSize);

    void configureSellerSkuPolicy(AdmissionRequest.ConfigureSellerSkuPolicy request);
    AdmissionResponse.QueueTicket join(AdmissionRequest.JoinQueue request);

    /**
     * 판매자가 Seller-SKU를 hot으로 표시하거나 해제한다. 기존 policy의 K를 그대로 쓰고, hot이면 Campaign 없이
     * 장바구니 checkout도 이 Seller-SKU의 ticket을 요구한다(ADR-0124).
     */
    void markHotSku(UUID sellerId, String skuId, boolean hotSku);

    /** Campaign 없이 Seller-SKU 범위 대기열에 들어간다. TTL 안에 승격될 수 없으면 QUEUE_FULL을 던진다. */
    AdmissionResponse.SellerSkuQueueTicket joinSellerSkuQueue(AdmissionRequest.JoinSellerSkuQueue request);

    /** Seller-SKU 범위 ticket의 현재 상태와 대기 위치·추정 대기 시간을 반환한다. */
    AdmissionResponse.SellerSkuQueueTicket findSellerSkuTicket(UUID sellerId, String skuId, UUID ticketId);

    /** hot SKU 장바구니 checkout 진입. ticket이 slot을 쥐고 있어야 하고, 이 호출이 CHECKOUT_STARTED로 바꾼다. */
    AdmissionResponse.SellerSkuQueueTicket requireSellerSkuCheckoutSlot(
            UUID sellerId, String skuId, UUID ticketId, String buyerRef);

    /** hot SKU checkout 뒤 slot을 돌려주고 다음 대기 ticket을 승격한다. */
    AdmissionResponse.SellerSkuQueueTicket releaseSellerSkuCheckoutSlot(UUID ticketId, CheckoutSlotReleaseReason reason);

    /** 이 Seller-SKU가 hot으로 표시돼 장바구니 checkout에 ticket이 필요한지. */
    boolean isHotSku(UUID sellerId, String skuId);

    /** 마지막으로 저장된 티켓 상태를 반환한다. 만료와 승격은 스케줄러 또는 상태 변경 작업에서 처리한다. */
    AdmissionResponse.QueueTicket find(UUID campaignId, UUID ticketId);

    AdmissionResponse.QueueTicket requireCheckoutSlot(UUID campaignId, UUID ticketId);
    AdmissionResponse.QueueTicket startCheckout(UUID campaignId, UUID ticketId);
    AdmissionResponse.QueueTicket releaseCheckoutSlot(UUID campaignId, UUID ticketId, CheckoutSlotReleaseReason reason);

}

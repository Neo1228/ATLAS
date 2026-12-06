package com.atlas.order.service;

import com.atlas.order.dto.response.CheckoutResponse;
import java.util.UUID;

public interface CheckoutPaymentService {
    int expireDueCheckouts();
    CheckoutResponse submit(UUID checkoutId);
    CheckoutResponse completeApproval(UUID checkoutId, String providerOrderId);
    CheckoutResponse reconcile(UUID checkoutId, String idempotencyKey);
    /** finalizer lease를 쥔 호출자만 checkout 상태를 갱신한다. */
    CheckoutResponse reconcileOwned(UUID checkoutId, String idempotencyKey, UUID leaseOwner);
    CheckoutResponse cancel(UUID checkoutId, String idempotencyKey);
    /** finalizer lease를 쥔 호출자만 checkout 상태를 갱신한다. */
    CheckoutResponse cancelOwned(UUID checkoutId, String idempotencyKey, UUID leaseOwner);
    /**
     * CAPTURED checkout의 원격 예약이 영구 해제된 뒤 seller order별 전액 환불과 정산 역분개를 진행한다.
     * lease를 쥔 finalizer만 호출하며, 환불이 끝나면 checkout을 terminal로 닫는다.
     */
    CheckoutResponse compensateOwned(UUID checkoutId, UUID leaseOwner);
    CheckoutResponse cancelFromProvider(UUID checkoutId, String cancelToken);
    CheckoutResponse find(UUID checkoutId);
}

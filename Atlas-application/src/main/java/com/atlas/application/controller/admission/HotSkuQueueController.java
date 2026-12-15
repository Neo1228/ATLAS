package com.atlas.application.controller.admission;

import com.atlas.account.service.AccountService;
import com.atlas.admission.dto.request.AdmissionRequest;
import com.atlas.admission.dto.response.AdmissionResponse;
import com.atlas.admission.service.AdmissionService;
import com.atlas.application.dto.request.AdmissionHttpRequest;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Campaign 없이 재고가 적은 핫 Seller-SKU를 기존 admission queue로 보내는 HTTP(ADR-0124).
 *
 * <p>판매자는 기존 policy(K)를 먼저 설정하고 이 API로 hot을 켠다. 구매자는 ticket을 받은 뒤 장바구니
 * checkout에 {@code X-Atlas-Queue-Ticket} 헤더로 ticket ID를 넘긴다. 대기 중이면 429와 위치·재시도
 * 힌트를 받고, {@code Retry-After}보다 자주 조회하지 않는다.
 */
@RestController
@RequestMapping("/api")
public class HotSkuQueueController {
    private final AdmissionService admission;
    private final AccountService accounts;

    public HotSkuQueueController(AdmissionService admission, AccountService accounts) {
        this.admission = admission;
        this.accounts = accounts;
    }

    @PutMapping("/sellers/{sellerId}/skus/{skuId}/admission-policy")
    public void configurePolicy(@PathVariable UUID sellerId, @PathVariable String skuId,
            @Valid @RequestBody AdmissionHttpRequest.ConfigureSellerSkuPolicy request) {
        admission.configureSellerSkuPolicy(
                new AdmissionRequest.ConfigureSellerSkuPolicy(sellerId, skuId, request.maxActiveCheckouts()));
    }

    @PutMapping("/sellers/{sellerId}/skus/{skuId}/admission-policy/hot")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void markHot(@PathVariable UUID sellerId, @PathVariable String skuId,
            @Valid @RequestBody AdmissionHttpRequest.MarkHotSku request) {
        admission.markHotSku(sellerId, skuId, request.hotSku());
    }

    @PostMapping("/skus/{sellerId}/{skuId}/queue-tickets")
    @ResponseStatus(HttpStatus.CREATED)
    public AdmissionResponse.SellerSkuQueueTicket join(@AuthenticationPrincipal Jwt jwt,
            @PathVariable UUID sellerId, @PathVariable String skuId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody AdmissionHttpRequest.JoinSellerSkuQueue request) {
        UUID accountId = UUID.fromString(jwt.getSubject());
        String buyerRef = accounts.requireOwnBuyerRef(accountId, request.buyerRef());
        return admission.joinSellerSkuQueue(
                new AdmissionRequest.JoinSellerSkuQueue(sellerId, skuId, buyerRef, idempotencyKey));
    }

    @GetMapping("/skus/{sellerId}/{queueSkuId}/queue-tickets/{queueTicketId}")
    public AdmissionResponse.SellerSkuQueueTicket find(@PathVariable UUID sellerId,
            @PathVariable String queueSkuId, @PathVariable UUID queueTicketId) {
        return admission.findSellerSkuTicket(sellerId, queueSkuId, queueTicketId);
    }
}

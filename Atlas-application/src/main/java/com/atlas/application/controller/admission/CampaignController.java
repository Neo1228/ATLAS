package com.atlas.application.controller.admission;

import com.atlas.application.dto.request.AdmissionHttpRequest;
import com.atlas.admission.dto.response.AdmissionResponse;
import com.atlas.admission.dto.request.AdmissionRequest;
import com.atlas.account.service.AccountService;
import com.atlas.admission.service.AdmissionService;
import com.atlas.admission.service.CampaignService;
import jakarta.validation.Valid;
import java.time.Duration;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class CampaignController {
    private final CampaignService campaigns;
    private final AdmissionService admission;
    private final AccountService accounts;

    public CampaignController(CampaignService campaigns, AdmissionService admission, AccountService accounts) {
        this.campaigns = campaigns;
        this.admission = admission;
        this.accounts = accounts;
    }

    @PostMapping("/campaigns")
    @ResponseStatus(HttpStatus.CREATED)
    public AdmissionResponse.Campaign create(@AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody AdmissionHttpRequest.CreateCampaign request) {
        UUID accountId = UUID.fromString(jwt.getSubject());
        accounts.requireSellerOwnership(accountId, request.sellerId());
        return campaigns.create(new AdmissionRequest.CreateCampaign(request.sellerId(), request.skuId(),
                request.queueTicketTtlSeconds() == null ? null : Duration.ofSeconds(request.queueTicketTtlSeconds())));
    }

    @PostMapping("/sellers/{sellerId}/campaigns/{campaignId}/close")
    public AdmissionResponse.Campaign close(@PathVariable UUID sellerId, @PathVariable UUID campaignId) {
        return campaigns.close(sellerId, campaignId);
    }

    @PostMapping("/campaigns/{campaignId}/open")
    public AdmissionResponse.Campaign open(@PathVariable UUID campaignId) {
        return campaigns.open(campaignId);
    }

    @GetMapping("/campaigns/{campaignId}")
    public AdmissionResponse.Campaign find(@PathVariable UUID campaignId) {
        return campaigns.find(campaignId);
    }

    @PostMapping("/campaigns/{campaignId}/tickets")
    @ResponseStatus(HttpStatus.CREATED)
    public AdmissionResponse.QueueTicket join(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID campaignId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody AdmissionHttpRequest.JoinQueue request) {
        UUID accountId = UUID.fromString(jwt.getSubject());
        String buyerRef = accounts.requireOwnBuyerRef(accountId, request.buyerRef());
        return admission.join(new AdmissionRequest.JoinQueue(campaignId, request.skuId(), buyerRef, idempotencyKey));
    }

    @GetMapping("/campaigns/{campaignId}/tickets/{ticketId}")
    public AdmissionResponse.QueueTicket findTicket(@PathVariable UUID campaignId, @PathVariable UUID ticketId) {
        return admission.find(campaignId, ticketId);
    }
}

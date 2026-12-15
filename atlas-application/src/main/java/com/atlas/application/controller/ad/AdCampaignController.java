package com.atlas.application.controller.ad;

import com.atlas.ad.dto.request.AdRequest;
import com.atlas.ad.dto.response.AdResponse;
import com.atlas.ad.service.AdCampaignService;
import com.atlas.application.dto.request.AdHttpRequest;
import jakarta.validation.Valid;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AdCampaignController {
    private final AdCampaignService campaigns;

    public AdCampaignController(AdCampaignService campaigns) {
        this.campaigns = campaigns;
    }

    @PostMapping("/api/sellers/{sellerId}/ad-campaigns")
    @ResponseStatus(HttpStatus.CREATED)
    public AdResponse.Campaign create(@PathVariable UUID sellerId,
            @Valid @RequestBody AdHttpRequest.CreateCampaign request) {
        return campaigns.createCampaign(sellerId, new AdRequest.CreateCampaign(request.name(), request.dailyBudgetWon(),
                request.bidCpm(), request.startsAt(), request.endsAt(), request.siteIds(), request.widths(),
                request.heights(), request.pacing(), request.frequencyCapLimit(),
                request.frequencyCapWindowSeconds()));
    }

    @GetMapping("/api/sellers/{sellerId}/ad-campaigns")
    public List<AdResponse.Campaign> list(@PathVariable UUID sellerId) {
        return campaigns.listCampaigns(sellerId);
    }

    @GetMapping("/api/sellers/{sellerId}/ad-campaigns/{campaignId}")
    public AdResponse.Campaign find(@PathVariable UUID sellerId, @PathVariable UUID campaignId) {
        return campaigns.findCampaign(sellerId, campaignId);
    }

    @PostMapping("/api/sellers/{sellerId}/ad-campaigns/{campaignId}/activate")
    public AdResponse.Campaign activate(@PathVariable UUID sellerId, @PathVariable UUID campaignId) {
        return campaigns.activateCampaign(sellerId, campaignId);
    }

    @PostMapping("/api/sellers/{sellerId}/ad-campaigns/{campaignId}/pause")
    public AdResponse.Campaign pause(@PathVariable UUID sellerId, @PathVariable UUID campaignId) {
        return campaigns.pauseCampaign(sellerId, campaignId);
    }

    @PutMapping("/api/sellers/{sellerId}/ad-campaigns/{campaignId}/budget")
    public AdResponse.Campaign updateBudget(@PathVariable UUID sellerId, @PathVariable UUID campaignId,
            @Valid @RequestBody AdHttpRequest.UpdateDailyBudget request) {
        return campaigns.updateDailyBudget(sellerId, campaignId, request.dailyBudgetWon());
    }

    @PostMapping("/api/sellers/{sellerId}/ad-campaigns/{campaignId}/creatives")
    @ResponseStatus(HttpStatus.CREATED)
    public AdResponse.Creative createCreative(@PathVariable UUID sellerId, @PathVariable UUID campaignId,
            @Valid @RequestBody AdHttpRequest.CreateCreative request) {
        return campaigns.createCreative(sellerId, campaignId, new AdRequest.CreateCreative(request.name(),
                request.headline(), request.imageUrl(), request.landingSkuId(), request.width(), request.height()));
    }

    @GetMapping("/api/sellers/{sellerId}/ad-campaigns/{campaignId}/creatives")
    public List<AdResponse.Creative> listCreatives(@PathVariable UUID sellerId, @PathVariable UUID campaignId) {
        return campaigns.listCreatives(sellerId, campaignId);
    }

    @GetMapping("/api/sellers/{sellerId}/ad-campaigns/{campaignId}/stats")
    public List<AdResponse.Stats> listStats(@PathVariable UUID sellerId, @PathVariable UUID campaignId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return campaigns.listStats(sellerId, campaignId, from, to);
    }

    @GetMapping("/api/sellers/{sellerId}/ad-campaigns/{campaignId}/ledger")
    public List<AdResponse.LedgerEntry> listLedger(@PathVariable UUID sellerId, @PathVariable UUID campaignId,
            @RequestParam(defaultValue = "50") int limit) {
        return campaigns.listLedger(sellerId, campaignId, limit);
    }

    @GetMapping("/api/sellers/{sellerId}/ad-campaigns/{campaignId}/reconciliation")
    public AdResponse.Reconciliation reconciliation(@PathVariable UUID sellerId, @PathVariable UUID campaignId) {
        return campaigns.reconcile(sellerId, campaignId);
    }
}

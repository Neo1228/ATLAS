package com.atlas.ad.service;

import com.atlas.ad.dto.request.AdRequest;
import com.atlas.ad.dto.response.AdResponse;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** 광고주가 캠페인·소재·예산을 관리하고 성과·원장을 조회하는 계약. */
public interface AdCampaignService {
    AdResponse.Campaign createCampaign(UUID sellerId, AdRequest.CreateCampaign request);
    AdResponse.Campaign activateCampaign(UUID sellerId, UUID campaignId);
    AdResponse.Campaign pauseCampaign(UUID sellerId, UUID campaignId);
    AdResponse.Campaign findCampaign(UUID sellerId, UUID campaignId);
    List<AdResponse.Campaign> listCampaigns(UUID sellerId);
    AdResponse.Campaign updateDailyBudget(UUID sellerId, UUID campaignId, long dailyBudgetWon);
    AdResponse.Creative createCreative(UUID sellerId, UUID campaignId, AdRequest.CreateCreative request);
    List<AdResponse.Creative> listCreatives(UUID sellerId, UUID campaignId);
    List<AdResponse.Stats> listStats(UUID sellerId, UUID campaignId, LocalDate from, LocalDate to);
    List<AdResponse.LedgerEntry> listLedger(UUID sellerId, UUID campaignId, int limit);
    AdResponse.Reconciliation reconcile(UUID sellerId, UUID campaignId);
}

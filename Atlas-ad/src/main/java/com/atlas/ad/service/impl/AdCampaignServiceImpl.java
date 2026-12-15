package com.atlas.ad.service.impl;

import com.atlas.ad.config.AdProperties;
import com.atlas.ad.dto.request.AdRequest;
import com.atlas.ad.dto.response.AdResponse;
import com.atlas.ad.exception.AdException;
import com.atlas.ad.model.AdCampaignStatus;
import com.atlas.ad.model.AdPacing;
import com.atlas.ad.model.Money;
import com.atlas.ad.persistence.projection.AdProjections.AdCampaign;
import com.atlas.ad.persistence.projection.AdProjections.AdCreative;
import com.atlas.ad.persistence.projection.AdProjections.AdStats;
import com.atlas.ad.repository.AdBidRepository;
import com.atlas.ad.repository.AdBudgetRepository;
import com.atlas.ad.repository.AdCampaignRepository;
import com.atlas.ad.repository.AdLedgerRepository;
import com.atlas.ad.repository.AdStatsRepository;
import com.atlas.ad.service.AdCampaignService;
import com.atlas.catalog.dto.response.CatalogResponse;
import com.atlas.catalog.model.ProductSalesChannel;
import com.atlas.catalog.service.SellerSkuService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AdCampaignServiceImpl implements AdCampaignService {
    private final AdCampaignRepository campaigns;
    private final AdBudgetRepository budgets;
    private final AdBidRepository bids;
    private final AdLedgerRepository ledger;
    private final AdStatsRepository stats;
    private final AdProperties properties;
    private final SellerSkuService sellerSkus;
    private final Clock clock;

    public AdCampaignServiceImpl(AdCampaignRepository campaigns, AdBudgetRepository budgets,
            AdBidRepository bids, AdLedgerRepository ledger, AdStatsRepository stats,
            AdProperties properties, SellerSkuService sellerSkus, Clock clock) {
        this.campaigns = campaigns;
        this.budgets = budgets;
        this.bids = bids;
        this.ledger = ledger;
        this.stats = stats;
        this.properties = properties;
        this.sellerSkus = sellerSkus;
        this.clock = clock;
    }

    @Override
    @Transactional
    public AdResponse.Campaign createCampaign(UUID sellerId, AdRequest.CreateCampaign request) {
        validateCampaign(request);
        UUID campaignId = UUID.randomUUID();
        Instant now = Instant.now(clock);
        campaigns.insertCampaign(campaignId, sellerId, request.name().trim(), request.dailyBudgetWon(),
                Money.parseCpmMicros(request.bidCpm()), request.startsAt(), request.endsAt(),
                joinStrings(request.siteIds()), joinInts(request.widths()), joinInts(request.heights()), now,
                parsePacing(request.pacing()), frequencyCapLimit(request), frequencyCapWindowSeconds(request));
        return campaignResponse(requireCampaign(campaignId));
    }

    @Override
    @Transactional
    public AdResponse.Campaign activateCampaign(UUID sellerId, UUID campaignId) {
        AdCampaign campaign = requireOwned(sellerId, campaignId);
        if (campaign.status() == AdCampaignStatus.ENDED) {
            throw new AdException(AdException.Code.CAMPAIGN_NOT_ACTIVE, "Ended campaign cannot be activated");
        }
        for (AdCreative creative : campaigns.findActiveCreatives(campaignId)) {
            requireOrderableSku(sellerId, creative.landingSkuId());
        }
        if (campaign.status() != AdCampaignStatus.ACTIVE) {
            campaigns.updateStatus(campaignId, campaign.status(), AdCampaignStatus.ACTIVE);
        }
        budgets.ensureBuckets(campaignId, today(), properties.budgetShards(), campaign.dailyBudgetWon());
        return campaignResponse(requireCampaign(campaignId));
    }

    @Override
    @Transactional
    public AdResponse.Campaign pauseCampaign(UUID sellerId, UUID campaignId) {
        AdCampaign campaign = requireOwned(sellerId, campaignId);
        if (campaign.status() != AdCampaignStatus.PAUSED) {
            campaigns.updateStatus(campaignId, campaign.status(), AdCampaignStatus.PAUSED);
        }
        return campaignResponse(requireCampaign(campaignId));
    }

    @Override
    @Transactional(readOnly = true)
    public AdResponse.Campaign findCampaign(UUID sellerId, UUID campaignId) {
        return campaignResponse(requireOwned(sellerId, campaignId));
    }

    @Override
    @Transactional(readOnly = true)
    public List<AdResponse.Campaign> listCampaigns(UUID sellerId) {
        return campaigns.listCampaigns(sellerId).stream().map(AdCampaignServiceImpl::campaignResponse).toList();
    }

    @Override
    @Transactional
    public AdResponse.Campaign updateDailyBudget(UUID sellerId, UUID campaignId, long dailyBudgetWon) {
        if (dailyBudgetWon <= 0) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "dailyBudgetWon must be positive");
        }
        requireOwned(sellerId, campaignId);
        LocalDate date = today();
        budgets.ensureBuckets(campaignId, date, properties.budgetShards(), dailyBudgetWon);
        if (!budgets.updateLimits(campaignId, date, properties.budgetShards(), dailyBudgetWon)) {
            throw new AdException(AdException.Code.BUDGET_TOO_LOW,
                    "dailyBudgetWon is below spent and reserved amount");
        }
        campaigns.updateBudget(campaignId, dailyBudgetWon);
        return campaignResponse(requireCampaign(campaignId));
    }

    @Override
    @Transactional
    public AdResponse.Creative createCreative(UUID sellerId, UUID campaignId, AdRequest.CreateCreative request) {
        AdCampaign campaign = requireOwned(sellerId, campaignId);
        if (campaign.status() == AdCampaignStatus.ENDED) {
            throw new AdException(AdException.Code.CAMPAIGN_NOT_ACTIVE, "Ended campaign cannot get new creative");
        }
        if (request.width() <= 0 || request.height() <= 0) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "Creative size must be positive");
        }
        if (request.headline() == null || request.headline().isBlank() || request.headline().length() > 100) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "headline must be 1..100 characters");
        }
        if (request.imageUrl() == null || !request.imageUrl().matches("^https?://\\S+$")) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "imageUrl must be http(s) URL");
        }
        if (request.landingSkuId() == null || request.landingSkuId().isBlank()) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "landingSkuId is required");
        }
        String landingSkuId = request.landingSkuId().trim();
        UUID productId = requireOrderableSku(sellerId, landingSkuId).productId();
        UUID creativeId = UUID.randomUUID();
        campaigns.insertCreative(creativeId, campaignId, request.name() == null ? "" : request.name().trim(),
                request.headline().trim(), request.imageUrl(), landingSkuId, productId,
                request.width(), request.height());
        return campaigns.findCreative(campaignId, creativeId)
                .map(AdCampaignServiceImpl::creativeResponse)
                .orElseThrow(() -> new IllegalStateException("Creative insert failed"));
    }

    @Override
    @Transactional(readOnly = true)
    public List<AdResponse.Creative> listCreatives(UUID sellerId, UUID campaignId) {
        requireOwned(sellerId, campaignId);
        return campaigns.listCreatives(campaignId).stream().map(AdCampaignServiceImpl::creativeResponse).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<AdResponse.Stats> listStats(UUID sellerId, UUID campaignId, LocalDate from, LocalDate to) {
        requireOwned(sellerId, campaignId);
        LocalDate end = to == null ? today() : to;
        LocalDate start = from == null ? end.minusDays(6) : from;
        if (start.isAfter(end)) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "from must not be after to");
        }
        return stats.stats(campaignId, start, end).stream().map(AdCampaignServiceImpl::statsResponse).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<AdResponse.LedgerEntry> listLedger(UUID sellerId, UUID campaignId, int limit) {
        requireOwned(sellerId, campaignId);
        int bounded = Math.max(1, Math.min(limit, 200));
        return ledger.listLedger(campaignId, bounded).stream()
                .map(entry -> new AdResponse.LedgerEntry(entry.entryId(), entry.bidId(), entry.eventId(),
                        entry.type().name(), entry.amountMicros(), entry.createdAt()))
                .toList();
    }

    @Override
    @Transactional(readOnly = true)
    public AdResponse.Reconciliation reconcile(UUID sellerId, UUID campaignId) {
        requireOwned(sellerId, campaignId);
        long spent = budgets.spentMicros(campaignId);
        long chargeLedger = ledger.chargeLedgerMicros(campaignId);
        long reserved = budgets.reservedMicros(campaignId);
        long activeReservations = bids.activeReservationMicros(campaignId);
        boolean matched = spent == chargeLedger && reserved == activeReservations;
        return new AdResponse.Reconciliation(campaignId.toString(), today().toString(), spent, chargeLedger,
                reserved, activeReservations, matched);
    }

    private CatalogResponse.SellerSku requireOrderableSku(UUID sellerId, String skuId) {
        CatalogResponse.SellerSku sku = sellerSkus.findOrderableSellerSku(
                sellerId, skuId, ProductSalesChannel.ONLINE_STORE);
        if (sku == null) {
            throw new AdException(AdException.Code.INVALID_REQUEST,
                    "landing SKU not found or not sellable: " + skuId);
        }
        return sku;
    }

    private void validateCampaign(AdRequest.CreateCampaign request) {
        if (request == null || request.name() == null || request.name().isBlank()) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "name is required");
        }
        if (request.dailyBudgetWon() <= 0) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "dailyBudgetWon must be positive");
        }
        long cpm;
        try {
            cpm = Money.parseCpmMicros(request.bidCpm());
        } catch (RuntimeException exception) {
            throw new AdException(AdException.Code.INVALID_REQUEST, exception.getMessage());
        }
        if (cpm <= 0) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "bidCpm must be positive");
        }
        if (request.startsAt() == null || request.endsAt() == null
                || !request.endsAt().isAfter(request.startsAt())) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "endsAt must be after startsAt");
        }
        validatePositiveInts(request.widths(), "widths");
        validatePositiveInts(request.heights(), "heights");
        parsePacing(request.pacing());
        frequencyCapLimit(request);
        frequencyCapWindowSeconds(request);
    }

    private static AdPacing parsePacing(String value) {
        if (value == null || value.isBlank()) return AdPacing.ASAP;
        try {
            return AdPacing.valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException exception) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "pacing must be ASAP or EVEN");
        }
    }

    private static int frequencyCapLimit(AdRequest.CreateCampaign request) {
        int limit = request.frequencyCapLimit() == null ? 0 : request.frequencyCapLimit();
        if (limit < 0) {
            throw new AdException(AdException.Code.INVALID_REQUEST, "frequencyCapLimit must not be negative");
        }
        return limit;
    }

    private static int frequencyCapWindowSeconds(AdRequest.CreateCampaign request) {
        int window = request.frequencyCapWindowSeconds() == null ? 3600 : request.frequencyCapWindowSeconds();
        if (window <= 0) {
            throw new AdException(AdException.Code.INVALID_REQUEST,
                    "frequencyCapWindowSeconds must be positive");
        }
        return window;
    }

    private static void validatePositiveInts(List<Integer> values, String name) {
        if (values == null) return;
        if (values.stream().anyMatch(value -> value == null || value <= 0)) {
            throw new AdException(AdException.Code.INVALID_REQUEST, name + " must contain positive integers");
        }
    }

    private AdCampaign requireCampaign(UUID campaignId) {
        return campaigns.findCampaign(campaignId)
                .orElseThrow(() -> new AdException(AdException.Code.CAMPAIGN_NOT_FOUND, "Campaign not found"));
    }

    private AdCampaign requireOwned(UUID sellerId, UUID campaignId) {
        AdCampaign campaign = requireCampaign(campaignId);
        if (!campaign.sellerId().equals(sellerId.toString())) {
            throw new AdException(AdException.Code.CAMPAIGN_NOT_FOUND, "Campaign not found");
        }
        return campaign;
    }

    private LocalDate today() {
        return LocalDate.ofInstant(Instant.now(clock), ZoneOffset.UTC);
    }

    private static String joinStrings(List<String> values) {
        return values == null ? "" : String.join(",", values.stream()
                .filter(value -> value != null && !value.isBlank()).map(String::trim).distinct().toList());
    }

    private static String joinInts(List<Integer> values) {
        return values == null ? "" : String.join(",", values.stream().map(String::valueOf).distinct().toList());
    }

    private static List<String> splitStrings(String value) {
        return value == null || value.isBlank() ? List.of() : List.of(value.split(","));
    }

    private static List<Integer> splitInts(String value) {
        return value == null || value.isBlank() ? List.of()
                : Arrays.stream(value.split(",")).map(Integer::valueOf).toList();
    }

    private static AdResponse.Campaign campaignResponse(AdCampaign campaign) {
        return new AdResponse.Campaign(campaign.campaignId(), campaign.sellerId(), campaign.name(),
                campaign.status(), campaign.dailyBudgetWon(),
                BigDecimal.valueOf(campaign.bidCpmMicros(), 6).toPlainString(), campaign.startsAt(),
                campaign.endsAt(), splitStrings(campaign.siteIds()), splitInts(campaign.widths()),
                splitInts(campaign.heights()), campaign.pacing(), campaign.frequencyCapLimit(),
                campaign.frequencyCapWindowSeconds());
    }

    private static AdResponse.Creative creativeResponse(AdCreative creative) {
        return new AdResponse.Creative(creative.creativeId(), creative.campaignId(), creative.name(),
                creative.headline(), creative.imageUrl(), creative.landingSkuId(), creative.productId(),
                creative.width(), creative.height(), creative.status().name());
    }

    private static AdResponse.Stats statsResponse(AdStats stats) {
        BigDecimal roas = stats.spendMicros() == 0
                ? BigDecimal.ZERO
                : BigDecimal.valueOf(stats.conversionValueMicros())
                        .divide(BigDecimal.valueOf(stats.spendMicros()), 6, RoundingMode.HALF_UP);
        return new AdResponse.Stats(stats.campaignId(), stats.date(), stats.impressions(), stats.clicks(),
                stats.conversions(), stats.spendMicros(), stats.conversionValueMicros(), roas);
    }
}

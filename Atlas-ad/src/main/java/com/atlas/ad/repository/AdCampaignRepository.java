package com.atlas.ad.repository;

import com.atlas.ad.model.AdCampaignStatus;
import com.atlas.ad.model.AdCreativeStatus;
import com.atlas.ad.model.AdPacing;
import com.atlas.ad.persistence.projection.AdProjections.AdCampaign;
import com.atlas.ad.persistence.projection.AdProjections.AdCreative;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AdCampaignRepository {
    private final JdbcTemplate jdbc;

    public AdCampaignRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insertCampaign(UUID campaignId, UUID sellerId, String name, long dailyBudgetWon,
            long bidCpmMicros, Instant startsAt, Instant endsAt, String siteIds, String widths, String heights,
            Instant now, AdPacing pacing, int frequencyCapLimit, int frequencyCapWindowSeconds) {
        jdbc.update("""
                INSERT INTO ad_campaign(campaign_id, seller_id, name, status, daily_budget_won, bid_cpm_micros,
                                        starts_at, ends_at, site_ids, widths, heights, created_at,
                                        pacing, frequency_cap_limit, frequency_cap_window_seconds)
                VALUES (?, ?, ?, 'DRAFT', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, campaignId, sellerId, name, dailyBudgetWon, bidCpmMicros,
                Timestamp.from(startsAt), Timestamp.from(endsAt), siteIds, widths, heights, Timestamp.from(now),
                pacing.name(), frequencyCapLimit, frequencyCapWindowSeconds);
    }

    public Optional<AdCampaign> findCampaign(UUID campaignId) {
        return jdbc.query("""
                SELECT campaign_id, seller_id, name, status, daily_budget_won, bid_cpm_micros,
                       starts_at, ends_at, site_ids, widths, heights, created_at,
                       pacing, frequency_cap_limit, frequency_cap_window_seconds
                FROM ad_campaign WHERE campaign_id = ?
                """, AdCampaignRepository::mapCampaign, campaignId).stream().findFirst();
    }

    public List<AdCampaign> listCampaigns(UUID sellerId) {
        return jdbc.query("""
                SELECT campaign_id, seller_id, name, status, daily_budget_won, bid_cpm_micros,
                       starts_at, ends_at, site_ids, widths, heights, created_at,
                       pacing, frequency_cap_limit, frequency_cap_window_seconds
                FROM ad_campaign WHERE seller_id = ? ORDER BY created_at DESC, campaign_id
                """, AdCampaignRepository::mapCampaign, sellerId);
    }

    public boolean updateStatus(UUID campaignId, AdCampaignStatus expected, AdCampaignStatus next) {
        return jdbc.update("UPDATE ad_campaign SET status = ? WHERE campaign_id = ? AND status = ?",
                next.name(), campaignId, expected.name()) == 1;
    }

    public boolean updateBudget(UUID campaignId, long dailyBudgetWon) {
        return jdbc.update("UPDATE ad_campaign SET daily_budget_won = ? WHERE campaign_id = ?",
                dailyBudgetWon, campaignId) == 1;
    }

    public void insertCreative(UUID creativeId, UUID campaignId, String name, String headline,
            String imageUrl, String landingSkuId, UUID productId, int width, int height) {
        jdbc.update("""
                INSERT INTO ad_creative(creative_id, campaign_id, name, headline, image_url, landing_sku_id,
                                        product_id, width, height, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE')
                """, creativeId, campaignId, name, headline, imageUrl, landingSkuId, productId, width, height);
    }

    public List<AdCreative> listCreatives(UUID campaignId) {
        return jdbc.query("""
                SELECT creative_id, campaign_id, name, headline, image_url, landing_sku_id, product_id,
                       width, height, status
                FROM ad_creative WHERE campaign_id = ? ORDER BY created_at, creative_id
                """, AdCampaignRepository::mapCreative, campaignId);
    }

    public Optional<AdCreative> findCreative(UUID campaignId, UUID creativeId) {
        return jdbc.query("""
                SELECT creative_id, campaign_id, name, headline, image_url, landing_sku_id, product_id,
                       width, height, status
                FROM ad_creative WHERE campaign_id = ? AND creative_id = ?
                """, AdCampaignRepository::mapCreative, campaignId, creativeId).stream().findFirst();
    }

    public List<AdCreative> findActiveCreatives(UUID campaignId) {
        return jdbc.query("""
                SELECT creative_id, campaign_id, name, headline, image_url, landing_sku_id, product_id,
                       width, height, status
                FROM ad_creative WHERE campaign_id = ? AND status = 'ACTIVE'
                ORDER BY width, height, creative_id
                """, AdCampaignRepository::mapCreative, campaignId);
    }

    /** ACTIVE이고 기간·사이트·지면·소재 크기 조건을 만족하는 캠페인을 찾는다. 예산은 여기서 판단하지 않는다. */
    public List<AdCampaign> findBiddableCampaigns(Instant now, String siteId, int width, int height) {
        return jdbc.query("""
                SELECT campaign_id, seller_id, name, status, daily_budget_won, bid_cpm_micros,
                       starts_at, ends_at, site_ids, widths, heights, created_at,
                       pacing, frequency_cap_limit, frequency_cap_window_seconds
                FROM ad_campaign
                WHERE status = 'ACTIVE' AND starts_at <= ? AND ends_at > ?
                  AND (site_ids = '' OR position(',' || ? || ',' in ',' || site_ids || ',') > 0)
                  AND (widths = '' OR position(',' || ? || ',' in ',' || widths || ',') > 0)
                  AND (heights = '' OR position(',' || ? || ',' in ',' || heights || ',') > 0)
                  AND EXISTS (SELECT 1 FROM ad_creative creative
                              WHERE creative.campaign_id = ad_campaign.campaign_id
                                AND creative.status = 'ACTIVE'
                                AND creative.width = ? AND creative.height = ?)
                ORDER BY bid_cpm_micros DESC, campaign_id
                LIMIT 20
                """, AdCampaignRepository::mapCampaign, Timestamp.from(now), Timestamp.from(now), siteId,
                Integer.toString(width), Integer.toString(height), width, height);
    }

    private static AdCampaign mapCampaign(ResultSet row, int number) throws SQLException {
        return new AdCampaign(row.getObject("campaign_id", UUID.class).toString(),
                row.getObject("seller_id", UUID.class).toString(), row.getString("name"),
                AdCampaignStatus.valueOf(row.getString("status")), row.getLong("daily_budget_won"),
                row.getLong("bid_cpm_micros"), row.getTimestamp("starts_at").toInstant(),
                row.getTimestamp("ends_at").toInstant(), row.getString("site_ids"),
                row.getString("widths"), row.getString("heights"),
                row.getTimestamp("created_at").toInstant(), AdPacing.valueOf(row.getString("pacing")),
                row.getInt("frequency_cap_limit"), row.getInt("frequency_cap_window_seconds"));
    }

    private static String uuidString(ResultSet row, String column) throws SQLException {
        UUID value = row.getObject(column, UUID.class);
        return value == null ? null : value.toString();
    }

    private static AdCreative mapCreative(ResultSet row, int number) throws SQLException {
        return new AdCreative(row.getObject("creative_id", UUID.class).toString(),
                row.getObject("campaign_id", UUID.class).toString(), row.getString("name"),
                row.getString("headline"), row.getString("image_url"), row.getString("landing_sku_id"),
                uuidString(row, "product_id"), row.getInt("width"), row.getInt("height"),
                AdCreativeStatus.valueOf(row.getString("status")));
    }
}

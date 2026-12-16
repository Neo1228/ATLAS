package com.atlas.ad.dto.response;

import com.atlas.ad.model.AdCampaignStatus;
import com.atlas.ad.model.AdCloseState.Reason;
import com.atlas.ad.model.AdPacing;
import com.atlas.ad.model.AdReservationStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public final class AdResponse {
    private AdResponse() {
    }

    public record Campaign(String campaignId, String sellerId, String name, AdCampaignStatus status,
            long dailyBudgetWon, String bidCpm, Instant startsAt, Instant endsAt,
            List<String> siteIds, List<Integer> widths, List<Integer> heights, AdPacing pacing,
            int frequencyCapLimit, int frequencyCapWindowSeconds) {
    }

    public record Creative(String creativeId, String campaignId, String name, String headline, String imageUrl,
            String landingSkuId, String productId, int width, int height, String status) {
    }

    public record OpenRtbBid(String id, List<SeatBid> seatbid, String cur, String bidid) {
        public record SeatBid(List<Bid> bid, String seat) {
        }

        public record Bid(String id, String impid, BigDecimal price, String adid, String crid, String cid,
                String adm, int w, int h) {
        }
    }

    public record BidOutcome(String bidId, String campaignId, String reservationStatus, long reservedMicros) {
    }

    public record EventResult(String eventId, String type, boolean duplicate, boolean charged, long chargedMicros) {
    }

    /** 캠페인과 날짜를 특정할 수 없는 실패는 회차 전체에 적용한다. 날짜 양 끝은 포함한다. */
    public record CloseStage(String stage, UUID campaignId, LocalDate from, LocalDate through,
            int attempted, int succeeded, int failed, int unresolved, Reason reason) {
        public boolean blocks() {
            return failed > 0 || unresolved > 0;
        }
    }

    public record CloseReport(List<CloseStage> stages) {
        public CloseReport {
            stages = List.copyOf(stages);
        }

        public boolean globalFailure() {
            return stages.stream().anyMatch(stage -> stage.blocks() && (stage.campaignId() == null
                    || stage.from() == null || stage.through() == null));
        }
    }

    public record Stats(String campaignId, String date, long impressions, long clicks, long conversions,
            long spendMicros, long conversionValueMicros, BigDecimal roas) {
    }

    public record LedgerEntry(String entryId, String bidId, String eventId, String type, long amountMicros,
            Instant createdAt) {
    }

    public record Reservation(String bidId, String campaignId, AdReservationStatus status, long amountMicros,
            Instant expiresAt) {
    }

    public record Reconciliation(String campaignId, String date, long spentMicros, long chargeLedgerMicros,
            long reservedMicros, long activeReservationMicros, boolean matched) {
    }
}

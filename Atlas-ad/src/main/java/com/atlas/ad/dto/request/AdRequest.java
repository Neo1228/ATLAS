package com.atlas.ad.dto.request;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public final class AdRequest {
    private AdRequest() {
    }

    public record CreateCampaign(String name, long dailyBudgetWon, String bidCpm, Instant startsAt, Instant endsAt,
            List<String> siteIds, List<Integer> widths, List<Integer> heights, String pacing,
            Integer frequencyCapLimit, Integer frequencyCapWindowSeconds) {
        public CreateCampaign(String name, long dailyBudgetWon, String bidCpm, Instant startsAt, Instant endsAt,
                List<String> siteIds, List<Integer> widths, List<Integer> heights) {
            this(name, dailyBudgetWon, bidCpm, startsAt, endsAt, siteIds, widths, heights, null, null, null);
        }
    }

    public record CreateCreative(String name, String headline, String imageUrl, String landingSkuId,
            int width, int height) {
    }

    /** OpenRTB 2.x의 입찰에 필요한 부분집합. 알 수 없는 필드는 무시한다. */
    public record OpenRtbBid(String id, List<Imp> imp, Site site, Integer tmax, List<String> cur, User user) {
        public OpenRtbBid(String id, List<Imp> imp, Site site, Integer tmax, List<String> cur) {
            this(id, imp, site, tmax, cur, null);
        }

        public record Imp(String id, Banner banner, BigDecimal bidfloor, String bidfloorcur) {
        }

        public record Banner(Integer w, Integer h) {
        }

        public record Site(String id, String domain) {
        }

        public record User(String id) {
        }
    }

    public record AuctionResults(List<Result> results) {
        public record Result(String bidId, String outcome) {
        }
    }

    public record Event(String eventId, String type, String bidId, Instant occurredAt, String orderId) {
        public Event(String eventId, String type, String bidId, Instant occurredAt) {
            this(eventId, type, bidId, occurredAt, null);
        }
    }
}

package com.atlas.application.dto.request;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;

public final class AdHttpRequest {
    private AdHttpRequest() {
    }

    public record CreateCampaign(@NotBlank @Size(max = 120) String name,
            @Min(1) long dailyBudgetWon,
            @NotBlank String bidCpm,
            @NotNull Instant startsAt,
            @NotNull Instant endsAt,
            List<@NotBlank String> siteIds,
            List<@Min(1) Integer> widths,
            List<@Min(1) Integer> heights,
            @Size(max = 8) String pacing,
            @Min(0) Integer frequencyCapLimit,
            @Min(1) Integer frequencyCapWindowSeconds) {
        public CreateCampaign(String name, long dailyBudgetWon, String bidCpm, Instant startsAt, Instant endsAt,
                List<String> siteIds, List<Integer> widths, List<Integer> heights) {
            this(name, dailyBudgetWon, bidCpm, startsAt, endsAt, siteIds, widths, heights, null, null, null);
        }
    }

    public record UpdateDailyBudget(@Min(1) long dailyBudgetWon) {
    }

    public record CreateCreative(@Size(max = 120) String name,
            @NotBlank @Size(max = 100) String headline,
            @NotBlank String imageUrl,
            @NotBlank String landingSkuId,
            @Min(1) int width,
            @Min(1) int height) {
    }
}

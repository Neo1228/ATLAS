package com.atlas.order.dto.request;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;

public final class SubscriptionRequest {
    private SubscriptionRequest() {
    }

    public record CreatePlan(
            @NotBlank @Size(max = 128) String skuId,
            @NotBlank @Size(max = 120) String name,
            @Min(1) long amountWon,
            @Min(1) @Max(366) int billingIntervalDays) {
    }

    public record UpdatePlan(@Min(1) long amountWon, @Min(1) @Max(366) int billingIntervalDays) {
    }

    public record Subscribe(@NotNull UUID planId, @Min(1) @Max(1000) int quantity) {
    }
}

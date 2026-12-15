package com.atlas.application.dto.request;

import com.atlas.settlement.model.PayPalBalanceReportDispositionType;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public final class SettlementHttpRequest {
    private SettlementHttpRequest() {
    }

    /** 외부 bank/provider reference만 담는다. recipient email과 authentication data는 넣지 않는다. */
    public record PayoutManualEvidence(
            @NotBlank @Size(max = 500) @Pattern(regexp = "[A-Za-z0-9가-힣 .,_:/-]+") String evidenceReference) {
    }

    /** audit reason만 담는다. credentials와 recipient email은 넣지 않는다. */
    public record PayoutOperatorAction(
            @NotBlank @Size(max = 500) @Pattern(regexp = "[A-Za-z0-9가-힣 .,/_:-]+") String reason) {
    }

    /** 운영자가 provider 에서 확인한 지급 결과. */
    public enum ProviderOutcome {
        PAID,
        NOT_PAID
    }

    /** manual evidence는 provider 사실로 제한한다. recipient identity와 새 payout amount는 받지 않는다. */
    public record PayoutProviderResolution(
            @NotNull ProviderOutcome outcome,
            @NotBlank @Size(max = 500) @Pattern(regexp = "[A-Za-z0-9가-힣 .,_:/-]+") String evidenceReference,
            @Pattern(regexp = "[A-Za-z0-9_-]{1,128}") String providerBatchId,
            @Pattern(regexp = "[A-Za-z0-9_-]{1,128}") String providerItemId,
            @Min(1) Long providerAmountMinor,
            @Pattern(regexp = "USD") String providerCurrency,
            @Min(0) Long providerFeeMinor) {
        @AssertTrue
        public boolean isValid() {
            if (outcome == ProviderOutcome.PAID) {
                return providerBatchId != null && providerItemId != null && providerAmountMinor != null
                        && "USD".equals(providerCurrency) && providerFeeMinor != null;
            }
            return outcome == ProviderOutcome.NOT_PAID && providerAmountMinor == null
                    && "USD".equals(providerCurrency) && Long.valueOf(0).equals(providerFeeMinor);
        }
    }

    /** Seller가 연결된 verified account email을 PayPal recipient로 확정한다. */
    public record SellerPayoutProfile(
            @NotBlank @Pattern(regexp = "[A-Z]{2}") String countryCode,
            @AssertTrue boolean usdWalletConfirmed,
            @AssertTrue boolean verifiedAccountEmailConfirmed) {
    }

    public record VerifySellerPayoutProfile(
            @Min(1) int profileVersion,
            @NotBlank @Size(max = 500) @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9._:/-]{0,499}") String evidenceReference) {
    }

    /** 대사 행에 기록할 운영자 disposition 요청입니다. */
    public record PayPalBalanceReportDisposition(
            @NotNull PayPalBalanceReportDispositionType disposition,
            @NotBlank @Size(max = 500) String reason) {
    }
}

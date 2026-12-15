package com.atlas.settlement.service.impl;

import com.atlas.settlement.model.PayoutDispatchRecord;
import com.atlas.settlement.model.PayoutProviderResult;
import com.atlas.settlement.service.PayoutDispatchOutcomeService;
import com.atlas.settlement.service.PayoutDispatchResultService;
import com.atlas.settlement.service.PayoutFxService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Service;

/** ADR-0057의 provider 결과 판정을 application scheduler 밖으로 옮긴 구현이다. */
@Service
public class PayoutDispatchResultServiceImpl implements PayoutDispatchResultService {
    private final PayoutDispatchOutcomeService outcomes;
    private final PayoutFxService conversions;

    public PayoutDispatchResultServiceImpl(PayoutDispatchOutcomeService outcomes, PayoutFxService conversions) {
        this.outcomes = outcomes;
        this.conversions = conversions;
    }

    @Override
    public Result handle(PayoutDispatchRecord record, PayoutProviderResult result, Duration retryDelay) {
        if (result == null || !safeProviderId(result.batchId())) {
            return review(record, "INVALID_BATCH_ID");
        }
        boolean batchMismatch = record.providerBatchId() != null
                && !record.providerBatchId().equals(result.batchId());
        boolean senderMismatch = result.senderBatchId() != null
                && !record.senderBatchId().equals(result.senderBatchId());
        boolean missingSenderOnCreate = record.providerBatchId() == null && result.senderBatchId() == null;
        if (batchMismatch || senderMismatch || missingSenderOnCreate) {
            return review(record, "BATCH_ID_MISMATCH");
        }
        String batchStatus = safe(result.rawBatchStatus(), "UNKNOWN");
        List<PayoutProviderResult.Item> items = result.items().stream()
                .filter(item -> record.senderItemId().equals(item.senderItemId())).toList();
        if (items.size() > 1) {
            return reviewWithEvidence(record, result.batchId(), batchStatus, null, null, "ITEM_MISMATCH");
        }
        if (items.isEmpty()) {
            if (isTerminalBatchFailure(result.batchStatus())) {
                return reviewWithEvidence(record, result.batchId(), batchStatus, null, null,
                        "BATCH_FAILED_WITHOUT_ITEM");
            }
            if (outcomes.accepted(record, result.batchId(), batchStatus, null, null,
                    null, null, retryDelay)) {
                return Result.WAITING;
            }
            return Result.NOOP;
        }
        PayoutProviderResult.Item item = items.getFirst();
        String itemStatus = safe(item.rawStatus(), "UNKNOWN");
        String providerItemId = safeProviderId(item.itemId()) ? item.itemId() : null;
        if (hasUnsupportedRecipientConversion(item, record.providerAmountMinor())) {
            return reviewWithEvidence(record, result.batchId(), batchStatus, providerItemId,
                    itemStatus, "RECIPIENT_CURRENCY_CONVERSION");
        }
        if (!"USD".equalsIgnoreCase(item.currency()) || item.amount() == null
                || item.amount().compareTo(BigDecimal.valueOf(record.providerAmountMinor(), 2)) != 0) {
            return reviewWithEvidence(record, result.batchId(), batchStatus, providerItemId,
                    itemStatus, "AMOUNT_OR_CURRENCY_MISMATCH");
        }
        if (item.status() == PayoutProviderResult.Status.SUCCESS) {
            return completed(record, result, batchStatus, item, itemStatus, providerItemId);
        }
        if (item.status() == PayoutProviderResult.Status.UNCLAIMED) {
            if (outcomes.unclaimed(record, result.batchId(), batchStatus, providerItemId, itemStatus,
                    null, null, retryDelay)) {
                return Result.UNCLAIMED;
            }
            return Result.NOOP;
        }
        if (isWaitingItemStatus(item.status())) {
            if (outcomes.accepted(record, result.batchId(), batchStatus, providerItemId, itemStatus,
                    null, null, retryDelay)) {
                return Result.WAITING;
            }
            return Result.NOOP;
        }
        if (isDefinitiveFailure(item.status())) {
            if (providerItemId == null || item.fee() == null || item.fee().signum() != 0
                    || !"USD".equalsIgnoreCase(item.feeCurrency())) {
                return reviewWithEvidence(record, result.batchId(), batchStatus, providerItemId,
                        itemStatus, "FAILED_FEE_UNCONFIRMED");
            }
            if (outcomes.fail(record, result.batchId(), batchStatus, providerItemId,
                    itemStatus, "PROVIDER_ITEM_FAILED", 0L, 0L)) {
                return Result.FAILED;
            }
            return Result.NOOP;
        }
        return reviewWithEvidence(record, result.batchId(), batchStatus, providerItemId,
                itemStatus, "UNKNOWN_PROVIDER_STATUS");
    }

    private Result completed(PayoutDispatchRecord record, PayoutProviderResult result, String batchStatus,
            PayoutProviderResult.Item item, String itemStatus, String providerItemId) {
        if (providerItemId == null || item.fee() == null || item.fee().signum() < 0
                || !"USD".equalsIgnoreCase(item.feeCurrency())) {
            return reviewWithEvidence(record, result.batchId(), batchStatus, providerItemId,
                    itemStatus, "FEE_OR_ITEM_ID_MISSING");
        }
        try {
            long feeMinor = item.fee().movePointRight(2).setScale(0, RoundingMode.UNNECESSARY).longValueExact();
            long feeWon = conversions.usdAmountToWonCeiling(item.fee(), record.fxRateWonPerUsd());
            if (outcomes.complete(record, result.batchId(), batchStatus, item.itemId(), itemStatus,
                    feeMinor, feeWon)) {
                return Result.COMPLETED;
            }
            return Result.NOOP;
        } catch (ArithmeticException | IllegalArgumentException exception) {
            return reviewWithEvidence(record, result.batchId(), batchStatus, providerItemId,
                    itemStatus, "INVALID_PROVIDER_FEE");
        }
    }

    private Result review(PayoutDispatchRecord record, String code) {
        return outcomes.review(record, code) ? Result.NEEDS_REVIEW : Result.NOOP;
    }

    private Result reviewWithEvidence(PayoutDispatchRecord record, String batchId, String batchStatus,
            String itemId, String itemStatus, String code) {
        outcomes.reviewWithEvidence(record, batchId, batchStatus, itemId, itemStatus, code);
        return Result.NEEDS_REVIEW;
    }

    private static boolean isWaitingItemStatus(PayoutProviderResult.Status status) {
        return status == PayoutProviderResult.Status.PENDING || status == PayoutProviderResult.Status.PROCESSING;
    }

    private static boolean isDefinitiveFailure(PayoutProviderResult.Status status) {
        return status == PayoutProviderResult.Status.FAILED || status == PayoutProviderResult.Status.DENIED;
    }

    private static boolean hasUnsupportedRecipientConversion(PayoutProviderResult.Item item, long payoutAmountMinor) {
        PayoutProviderResult.Conversion conversion = item.conversion();
        if (!conversion.present()) return false;
        BigDecimal expected = BigDecimal.valueOf(payoutAmountMinor, 2);
        return !"USD".equalsIgnoreCase(conversion.fromCurrency())
                || !"USD".equalsIgnoreCase(conversion.toCurrency())
                || conversion.fromAmount() == null || conversion.fromAmount().compareTo(expected) != 0
                || conversion.toAmount() == null || conversion.toAmount().compareTo(expected) != 0
                || conversion.rate() == null || conversion.rate().compareTo(BigDecimal.ONE) != 0;
    }

    private static boolean isTerminalBatchFailure(PayoutProviderResult.BatchStatus status) {
        return switch (status) {
            case FAILED, DENIED, CANCELED, CANCELLED -> true;
            case PENDING, PROCESSING, SUCCESS, UNKNOWN -> false;
        };
    }

    private static boolean safeProviderId(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,128}");
    }

    private static String safe(String value, String fallback) {
        if (value == null) return fallback;
        String normalized = value.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9_]", "_");
        return normalized.length() > 32 ? normalized.substring(0, 32) : normalized;
    }
}

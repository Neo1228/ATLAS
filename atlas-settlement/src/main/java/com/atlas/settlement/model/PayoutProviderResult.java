package com.atlas.settlement.model;

import java.math.BigDecimal;
import java.util.List;

/** PayPal Payouts 응답을 settlement가 해석할 수 있는 중립 사실로 옮긴 값이다. */
public record PayoutProviderResult(
        String batchId,
        String senderBatchId,
        String rawBatchStatus,
        BatchStatus batchStatus,
        List<Item> items) {
    public PayoutProviderResult {
        items = items == null ? List.of() : List.copyOf(items);
    }

    public record Item(
            String itemId,
            String senderItemId,
            String rawStatus,
            Status status,
            String currency,
            BigDecimal amount,
            BigDecimal fee,
            String feeCurrency,
            Conversion conversion) {
        public Item {
            conversion = conversion == null ? Conversion.none() : conversion;
        }
    }

    /** 수취인 통화 변환 사실. 변환 객체가 비어 있어도 present=true로 원문 존재를 보존한다. */
    public record Conversion(
            boolean present,
            String fromCurrency,
            BigDecimal fromAmount,
            String toCurrency,
            BigDecimal toAmount,
            BigDecimal rate) {
        public static Conversion none() {
            return new Conversion(false, null, null, null, null, null);
        }
    }

    public enum BatchStatus {
        DENIED, PENDING, PROCESSING, SUCCESS, CANCELED, FAILED, CANCELLED, UNKNOWN
    }

    public enum Status {
        SUCCESS, FAILED, PENDING, UNCLAIMED, RETURNED, ONHOLD, BLOCKED, REFUNDED, REVERSED, PROCESSING, DENIED,
        UNKNOWN
    }
}

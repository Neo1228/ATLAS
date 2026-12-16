package com.atlas.ad.model;

public enum AdCloseState {
    PENDING, WAITING, REVIEW, LEGACY_REVIEW, SEALED;

    /** 지표에 원천 ID나 예외 메시지를 노출하지 않는 제한된 사유 집합. */
    public enum Reason {
        MATCHED, CONVERSION_FAILED, ADJUSTMENT_FAILED, BACKFILL_MISSING, CONVERSION_MISSING,
        CLOSED_CLICK, SOURCE_MISSING, ITEM_MISMATCH, ADJUSTMENT_MISSING, ADJUSTMENT_MISMATCH,
        TOTAL_MISMATCH, OVERFLOW, SNAPSHOT_CONFLICT, UNKNOWN_BASELINE, LOCKED, TIMEOUT,
        TRANSACTION_FAILED, INPUT_CHANGED, ATTRIBUTION_PAUSED, AUDIT_HINT_FAILED, STALE;

        public boolean requiresReview() {
            return switch (this) {
                case CLOSED_CLICK, SOURCE_MISSING, ITEM_MISMATCH, ADJUSTMENT_MISMATCH, TOTAL_MISMATCH,
                        OVERFLOW, SNAPSHOT_CONFLICT, INPUT_CHANGED -> true;
                default -> false;
            };
        }
    }

    public enum Kind {
        ORIGINAL, ITEM, ADJUSTMENT
    }

    public enum Difference {
        ADDED, REMOVED, AMOUNT, UNKNOWN_BASELINE
    }
}

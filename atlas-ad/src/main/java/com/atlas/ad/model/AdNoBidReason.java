package com.atlas.ad.model;

/** 입찰하지 않은 이유. 시스템 실패와 구분해 지표로 센다. */
public enum AdNoBidReason {
    NONE, NO_ACTIVE_CAMPAIGN, SIZE_MISMATCH, SITE_MISMATCH, FLOOR_ABOVE_BID,
    BUDGET_EXHAUSTED, DEADLINE, DUPLICATE_REQUEST, INVALID_REQUEST
}

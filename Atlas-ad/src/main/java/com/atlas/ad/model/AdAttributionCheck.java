package com.atlas.ad.model;

/** 원 전환은 수정하지 않는다. 출처를 모르는 항목과 다른 주문임을 증명한 항목을 구별한다. */
public enum AdAttributionCheck {
    CONSISTENT, NO_ITEMS, NO_SOURCE, MIXED, VALUE_MISMATCH, ALLOCATION_DRIFT
}

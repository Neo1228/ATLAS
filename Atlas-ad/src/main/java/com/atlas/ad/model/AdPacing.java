package com.atlas.ad.model;

/** 캠페인 지출 속도. ASAP는 일일 예산을 즉시 쓰고, EVEN은 UTC 하루 경과 비율만큼 허용한다. */
public enum AdPacing {
    ASAP,
    EVEN
}

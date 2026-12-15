package com.atlas.application.persistence.projection;

/** 최근 window의 핫 SKU 공정성 요약. seller·sku tag를 metric에 노출하지 않기 위한 전역 집계다. */
public record AdmissionFairnessSnapshot(double worstJainIndex, double maxRepeatShare, double waiterExpiredRatio) {
}

package com.atlas.application.persistence.projection;

/** scanner가 찾은 원장 드리프트의 식별자. finding row 유무와 무관하다. */
public record ReconciliationDrift(String checkName, String sourceType, String sourceId) {
}

package com.atlas.catalogsearch.dto.request;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.time.Instant;
import java.util.UUID;

/**
 * topic에서 읽은 상품 변경 이벤트. 계약의 정본은 atlas-catalog의 {@code ProductChangeResponse}이고, 이 모듈은 catalog에
 * 코드로 의존하지 않으므로 같은 필드를 따로 선언한다(필드 추가는 같은 schemaVersion이라 모르는 필드는 무시한다).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ProductChangeRequest(int schemaVersion, long eventId, UUID productId, long version, UUID sellerId,
        UUID primaryCategoryId, String name, String description, String status, boolean onlineAvailable, Instant occurredAt) {
}

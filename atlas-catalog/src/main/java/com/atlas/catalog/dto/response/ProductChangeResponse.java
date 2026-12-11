package com.atlas.catalog.dto.response;

import java.time.Instant;
import java.util.UUID;

/**
 * Kafka topic에 실리는 상품 변경 이벤트(ADR-0168). 검색 read model이 원본을 다시 읽지 않고 한 행을 만들 수 있도록
 * 검색에 쓰는 상태 전부를 싣는다. n-gram은 싣지 않고 소비자가 같은 규칙으로 계산한다(V14와 같은 함수를 read model DB가 갖는다).
 * {@code version}이 낮은 이벤트는 소비자가 무시한다. 필드를 더하는 것은 같은 버전이고, 이름·형식·뜻을 바꾸거나 지우면
 * {@link #SCHEMA_VERSION}을 올린다.
 */
public record ProductChangeResponse(int schemaVersion, long eventId, UUID productId, long version, UUID sellerId,
        UUID primaryCategoryId, String name, String description, String status, boolean onlineAvailable, Instant occurredAt) {
    public static final int SCHEMA_VERSION = 1;
}

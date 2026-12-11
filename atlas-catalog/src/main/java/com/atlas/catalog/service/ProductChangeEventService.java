package com.atlas.catalog.service;

import java.time.Duration;

/** 상품 변경 outbox를 읽어 publisher로 내보낸다(ADR-0168). */
public interface ProductChangeEventService {
    /**
     * 아직 나가지 않은 변경을 한 묶음 읽어 publisher로 보낸 뒤에만 나간 것으로 표시한다. 하나의 트랜잭션이라 publisher가
     * 예외를 던지면 표시가 롤백되어 같은 묶음을 다시 보낸다. replica가 여럿이어도 {@code SKIP LOCKED}로 서로 다른 행을
     * 잡는다. 이 경우 묶음 사이의 순서는 보장되지 않고, 소비자의 version 비교가 순서 역전을 흡수한다.
     *
     * @return 나간 변경 행 수(같은 상품의 행은 이벤트 하나로 합쳐진다)
     */
    int relay(int batchSize, ProductChangePublisher publisher);

    /** 아직 나가지 않은 변경 행 수. */
    long unpublishedCount();

    /** 나간 지 {@code retention}이 지난 행을 최대 {@code limit}개 지운다. */
    int purgePublished(Duration retention, int limit);
}

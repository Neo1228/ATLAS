package com.atlas.catalog.service;

import java.time.Duration;

/** 상품 변경 outbox를 읽어 publisher로 내보낸다(ADR-0168). */
public interface ProductChangeEventService {
    /**
     * 아직 나가지 않은 변경을 lease로 claim한 뒤 publisher로 보내고, 성공하면 lease token을 확인해 published로
     * 표시한다. publish는 DB transaction 밖에서 실행한다. replica가 여럿이어도 lease가 겹치지 않으며, publish 뒤
     * 프로세스가 죽으면 lease가 만료된 뒤 같은 묶음을 다시 보낸다(at-least-once, 소비자 version 비교로 중복 흡수).
     *
     * @return 이번 호출에서 published로 표시한 변경 행 수(같은 상품의 행은 이벤트 하나로 합쳐진다)
     */
    int relay(int batchSize, Duration leaseDuration, ProductChangePublisher publisher);

    default int relay(int batchSize, ProductChangePublisher publisher) {
        return relay(batchSize, Duration.ofSeconds(30), publisher);
    }

    /** 아직 나가지 않은 변경 행 수. */
    long unpublishedCount();

    /** 아직 나가지 않은 변경 중 가장 오래된 행의 나이(초). backlog가 없으면 0. */
    double oldestUnpublishedAgeSeconds();

    /** 나간 지 {@code retention}이 지난 행을 최대 {@code limit}개 지운다. */
    int purgePublished(Duration retention, int limit);
}

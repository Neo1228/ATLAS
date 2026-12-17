package com.atlas.settlement.service;

import java.time.Duration;

/**
 * 원장 항목 이벤트 로그(V41)를 relay 가 읽어 publisher 로 내보내는 진입점. 로그는 xmin 안전 규칙으로만 읽는다(ADR-0067).
 */
public interface SettlementEntryEventService {
    String RELAY_GROUP = "kafka-relay";

    /**
     * lease 를 잡고 cursor 뒤의 안전한 항목을 최대 batchSize 건 내보낸 뒤 cursor 를 옮긴다. 대사 간격이 지났으면 같은 묶음
     * 끝까지의 판매자별 대사 값도 함께 내보내고 대사 구간을 옮긴다. 전송은 DB 트랜잭션 밖에서 한다.
     *
     * @return 내보낸 항목 수. lease 를 못 잡았거나 보낼 것이 없으면 0
     */
    int relay(int batchSize, Duration leaseDuration, Duration checksumInterval, SettlementEntryEventPublisher publisher);

    /**
     * 원장 항목마다 이벤트가 있는지 대조한다. 이전 대조의 끝에서 overlap 만큼 되돌아간 곳부터(늦게 커밋되는 항목 흡수)
     * 지금 - margin 까지 훑고, 이벤트 없는 항목 수를 돌려준다. 끝은 앞으로만 간다. 이벤트 로그와 투영 사이는 relay 의
     * 대사 구간 값이 맡고, 이 대조는 원장과 이벤트 로그 사이를 맡는다.
     */
    long auditCoverage(Duration margin, Duration overlap);

    /** cursor 뒤에 쌓인 항목 수(아직 xmin horizon 위에 있어 못 읽는 것 포함). */
    long lagEvents();

    /** relay cursor 뒤에 남은 가장 오래된 항목 이벤트의 나이(초). backlog가 없으면 0. */
    double oldestLagSeconds();

    /** 커밋됐지만 horizon 위에 있어 못 읽는 가장 오래된 항목의 나이(초). 없으면 0. */
    double stalledSeconds();
}

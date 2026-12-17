package com.atlas.settlement.service;

import com.atlas.settlement.dto.response.SettlementEntryEventResponse;
import com.atlas.settlement.dto.response.SettlementProjectionResponse;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * 원장 항목 이벤트를 투영 DB에 적용하고, 원본의 대사 값과 비교하고, 투영을 읽는다(ADR-0167). 투영 DB는 원본(settlement) DB와
 * 다른 PostgreSQL이고 {@code atlas.settlement.projection.enabled=true}인 JVM에서만 켜진다.
 */
public interface SettlementProjectionService {
    /**
     * poll 한 번의 메시지를 도착 순서대로 한 트랜잭션에서 처리한다. 연속한 항목은 문장 하나로 적용하고, 대사 값을 만나면 그
     * 앞의 항목을 먼저 적용한 뒤 비교한다. 같은 판매자의 항목과 대사 값은 같은 partition 이라 대사 값은 항상 구간 안의 모든
     * 항목 뒤에 도착하므로 불일치는 곧 drift 다. 이미 적용된 항목은 유일 제약이 걸러 낸다.
     */
    SettlementProjectionResponse.Batch process(List<SettlementEntryEventResponse> messages);

    /** 투영 대사 불일치가 남아 있는 구간 수. */
    long driftCount();

    SettlementProjectionResponse.Balance balance(UUID sellerId);

    /** UTC 날짜 [from, to] 안의 합계. {@code to}가 {@code from}보다 앞이면 {@link IllegalArgumentException}이다. */
    SettlementProjectionResponse.Period period(UUID sellerId, LocalDate from, LocalDate to);
}

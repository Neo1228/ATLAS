package com.atlas.settlement.service;

import com.atlas.settlement.dto.response.SettlementEntryEventResponse;
import java.util.List;

/**
 * 안전하게 읽은 원장 항목 이벤트와 대사 구간 값을 settlement DB 밖으로 내보낸다. settlement 모듈은 전송 수단(Kafka)을
 * 모른다.
 *
 * <p>모든 항목이 전달됐을 때만 정상 반환해야 하고, 일부라도 실패하면 예외를 던진다. 그러면 relay 는 cursor 를 옮기지 않고
 * 같은 묶음을 다시 보낸다(at-least-once, 중복은 소비자가 ledgerEntryId 로 거른다). 구현은 같은 판매자의 항목을 먼저, 그
 * 판매자의 대사 값을 나중에 같은 partition 에 보내야 한다(소비자가 대사 값 앞의 항목을 모두 적용한 뒤 비교하는 근거).
 */
public interface SettlementEntryEventPublisher {
    void publish(List<SettlementEntryEventResponse.Entry> entries,
            List<SettlementEntryEventResponse.Checksum> checksums);
}

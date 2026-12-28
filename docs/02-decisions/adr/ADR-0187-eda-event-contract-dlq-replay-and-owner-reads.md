# ADR-0187: EDA 이벤트 계약, DLQ 운영 재처리, 교차 소유 읽기 제거

- 상태: 채택
- 날짜: 2026-12-16
- 관련: [#1312](https://github.com/Neo1228/ATLAS/issues/1312), [ADR-0177](ADR-0177-event-outbox-fencing-and-over-split-consolidation.md), [ADR-0179](ADR-0179-eda-transition-preconditions-and-evidence.md), [ADR-0181](ADR-0181-event-boundary-backlog-inbox-observability.md), [ADR-0185](ADR-0185-event-dlq-shared-fx-and-expiry-cursor.md), 후속 [ADR-0188](ADR-0188-eda-polling-ordering-dlq-retry-and-schema-contracts.md), [EXP-208](../../03-experiments/EXP-208-remaining-limits-measurement.md)
- 관련 결정: [D-280](../00-governance/decision-log.md)

## 결정

1. **이벤트 envelope**
   - Kafka producer는 모든 레코드에 `event-id`와 `schema-version` header 부착; 빈 event id와 envelope가 깨진 audit 이벤트는 발행 전에 거부
   - 정산 checksum 이벤트는 `sellerId:checksum:<fromTxSeq>:<toTxSeq>` 형태의 안정된 event id 보유
   - notification consumer는 `EventInFlightException`을 DLQ로 보내지 않고 일정 간격으로 무한 재시도; 그 외 실패만 DLQ로 보내고 `atlas.notification.consumer.dead_lettered`는 성공한 DLQ 발행만 집계
   - 상품 변경 outbox claim은 원본 상품이 사라진 미발행 고아 행을 정리하고, claim 대상에서 제외해 영구 backlog 방지
2. **DLQ 운영 재처리**
   - `GET /api/internal/event-dlq/{topic}/records?limit=N`은 `<topic>.dlq`에서 bounded batch를 읽어 원문과 header 표시
   - `POST /api/internal/event-dlq/{topic}/replay?limit=N`은 허용 목록의 원본 topic으로 key·value·header를 다시 보내고 `dlq-replay` header에 원본 위치 기록; 여러 레코드는 하나라도 검증에 실패하면 전체 전송 취소
   - operator Basic 인증은 별도 security chain과 `EVENT_DLQ_OPERATOR` role로 분리하고 기본 꺼짐; 애플리케이션은 DLQ 레코드를 삭제 미수행; 보존 정책은 Kafka topic `retention.ms`로 정하며 기본 계약은 14일, 최소 1일
3. **교차 소유 읽기 제거**
   - application 모듈이 소유하지 않은 테이블을 직접 읽지 않도록 주문·결제·정산 소유 공개 조회 계약으로 이전
   - `ModularDataOwnershipTest`가 application의 선언되지 않은 교차 소유 read를 실패시키고, 허용 목록은 ADR-0141 admission tombstone purge의 `admission_ticket`·`purchase_order`만 유지

## 대안과 한계

- DLQ producer/consumer를 Kafka admin API 대신 consumer assign + producer로 구현해 토픽 삭제 권한 없이 읽기·재발행만 수행; 반복 조회는 항상 가장 오래된 보존 record부터 같은 batch를 돌려주며 cursor pagination 없음
- payload를 자동 수정 금지; 읽을 수 없는 원문을 그대로 재발행하면 다시 DLQ로 갈 수 있으므로 운영자가 원인을 고친 뒤 재처리 필요
- 유지보수 작업으로 남는 예외는 admission tombstone purge뿐이며, 새 교차 소유 SQL은 guard test에서 차단
